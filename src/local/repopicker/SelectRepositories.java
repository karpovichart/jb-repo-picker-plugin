package local.repopicker;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.module.ModifiableModuleModel;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.ui.DocumentAdapter;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.JTextField;
import javax.swing.KeyStroke;
import javax.swing.ListSelectionModel;
import javax.swing.event.DocumentEvent;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.GridLayout;
import java.awt.event.ActionEvent;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

public final class SelectRepositories extends AnAction {
    private static final Pattern SSH_REMOTE = Pattern.compile("(?:[^@/:]+@)?(\\[[^\\]]+\\]|[^/:]+):(.+)");

    @Override
    public ActionUpdateThread getActionUpdateThread() {
        return ActionUpdateThread.BGT;
    }

    @Override
    public void update(AnActionEvent event) {
        Project project = event.getProject();
        event.getPresentation().setEnabled(project != null && project.getBasePath() != null);
    }

    @Override
    public void actionPerformed(AnActionEvent event) {
        Project project = event.getProject();
        if (project == null || project.getBasePath() == null) {
            return;
        }

        Path projectPath = Path.of(project.getBasePath());
        ModuleManager manager = ModuleManager.getInstance(project);
        Map<Path, Module> attached = new LinkedHashMap<>();
        for (Module module : manager.getModules()) {
            String moduleFile = module.getModuleFilePath();
            if (moduleFile != null && !moduleFile.isBlank()) {
                attached.put(Path.of(moduleFile).toAbsolutePath().normalize(), module);
            }
        }

        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Finding Repositories", true) {
            private List<Repository> repositories = List.of();
            private Path projectRoot;
            private IOException error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    projectRoot = projectPath.toRealPath();
                    repositories = findRepositories(projectRoot, attached, indicator);
                } catch (IOException failure) {
                    error = failure;
                }
            }

            @Override
            public void onSuccess() {
                if (project.isDisposed()) {
                    return;
                }
                if (error != null) {
                    Messages.showErrorDialog(project, error.getMessage(), "Could Not List Repositories");
                } else if (repositories.isEmpty()) {
                    Messages.showInfoMessage(project, "No projects with a single .idea/*.iml file were found.",
                            "Select Repositories");
                } else {
                    new RepositoryDialog(project, manager, projectRoot, repositories).show();
                }
            }
        });
    }

    private static List<Repository> findRepositories(Path projectRoot, Map<Path, Module> attached,
                                                     ProgressIndicator indicator) throws IOException {
        Path projectsDirectory = projectRoot.getParent();
        if (projectsDirectory == null) {
            return List.of();
        }

        List<Repository> repositories = new ArrayList<>();
        scan(projectsDirectory, projectsDirectory, projectRoot, attached, indicator, repositories);
        return repositories.stream().sorted(Comparator.comparing(Repository::group)
                .thenComparing(Repository::root)).toList();
    }

    private static void scan(Path directory, Path projectsDirectory, Path projectRoot, Map<Path, Module> attached,
                             ProgressIndicator indicator, List<Repository> repositories) throws IOException {
        indicator.checkCanceled();
        if (directory.equals(projectRoot)) {
            return;
        }
        if (!directory.equals(projectsDirectory)) {
            Path idea = directory.resolve(".idea");
            if (Files.isDirectory(idea)) {
                try (Stream<Path> files = Files.list(idea)) {
                    List<Path> modules = files.filter(Files::isRegularFile)
                            .filter(path -> !Files.isSymbolicLink(path) && path.toString().endsWith(".iml"))
                            .limit(2).toList();
                    if (modules.size() == 1) {
                        Path module = modules.getFirst();
                        Path parent = directory.getParent();
                        String group = projectsDirectory.equals(parent)
                                ? remoteGroup(directory).orElse("Ungrouped")
                                : projectsDirectory.relativize(parent).toString();
                        repositories.add(new Repository(directory, module, attached.get(module), group));
                    }
                }
                return;
            }
            if (Files.exists(directory.resolve(".git"))) {
                return;
            }
        }
        try (Stream<Path> directories = Files.list(directory)) {
            for (Path child : directories.filter(path -> !Files.isSymbolicLink(path) && Files.isDirectory(path))
                    .filter(path -> !path.getFileName().toString().startsWith(".")).toList()) {
                scan(child, projectsDirectory, projectRoot, attached, indicator, repositories);
            }
        }
    }

    private static Optional<String> remoteGroup(Path directory) {
        if (!Files.exists(directory.resolve(".git"))) {
            return Optional.empty();
        }
        try {
            Process git = new ProcessBuilder("git", "config", "--local", "--get", "remote.origin.url")
                    .directory(directory.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try (InputStream output = git.getInputStream()) {
                if (git.waitFor(1, TimeUnit.SECONDS) && git.exitValue() == 0) {
                    return parseRemoteGroup(new String(output.readAllBytes(), StandardCharsets.UTF_8).strip());
                }
            } finally {
                if (git.isAlive()) {
                    git.destroyForcibly();
                }
            }
        } catch (IOException ignored) {
            // A repository can still be selected when Git is unavailable.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        return Optional.empty();
    }

    static Optional<String> parseRemoteGroup(String remote) {
        String host;
        String path;
        try {
            if (remote.contains("://")) {
                URI uri = URI.create(remote);
                host = uri.getHost();
                path = uri.getPath();
                if (host != null && uri.getPort() != -1) {
                    host += ":" + uri.getPort();
                }
            } else {
                Matcher ssh = SSH_REMOTE.matcher(remote);
                if (!ssh.matches()) {
                    return Optional.empty();
                }
                host = ssh.group(1);
                path = ssh.group(2);
            }
        } catch (IllegalArgumentException invalidRemote) {
            return Optional.empty();
        }
        if (host == null || path == null) {
            return Optional.empty();
        }
        String relativePath = path.replaceAll("^/+|/+$", "");
        int separator = relativePath.lastIndexOf('/');
        if (separator <= 0) {
            return Optional.empty();
        }
        return Optional.of(host + "/" + relativePath.substring(0, separator));
    }

    private record Repository(Path root, Path moduleFile, Module attachedModule, String group) {}

    static boolean matchesSearch(String path, String group, String query) {
        String searchable = (path + " " + group).toLowerCase(Locale.ROOT);
        for (String term : query.strip().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (!searchable.contains(term)) {
                return false;
            }
        }
        return true;
    }

    enum PresetMode {
        REPLACE, ADD, REMOVE;

        boolean selected(boolean currentlySelected, boolean inPreset) {
            return switch (this) {
                case REPLACE -> inPreset;
                case ADD -> currentlySelected || inPreset;
                case REMOVE -> currentlySelected && !inPreset;
            };
        }
    }

    private static final class RepositoryDialog extends DialogWrapper {
        private final Project project;
        private final ModuleManager manager;
        private final Path projectRoot;
        private final RepositoryPresets presets;
        private final Map<Repository, JCheckBox> selections = new LinkedHashMap<>();
        private final DefaultListModel<RepositoryPresets.Preset> presetListModel = new DefaultListModel<>();
        private final JList<RepositoryPresets.Preset> presetList = new JList<>(presetListModel);
        private final JLabel presetStatus = new JLabel();
        private final JTextField search = new JTextField();
        private final List<GroupRow> groupRows = new ArrayList<>();

        private RepositoryDialog(Project project, ModuleManager manager, Path projectRoot, List<Repository> repositories) {
            super(project);
            this.project = project;
            this.manager = manager;
            this.projectRoot = projectRoot;
            this.presets = project.getService(RepositoryPresets.class);
            setTitle("Select Repositories");
            setOKButtonText("Apply");
            for (Repository repository : repositories) {
                JCheckBox checkbox = new JCheckBox(repository.root().getFileName().toString(),
                        repository.attachedModule() != null);
                checkbox.setToolTipText(repository.root().toString());
                selections.put(repository, checkbox);
            }
            init();
        }

        @Override
        protected JComponent createCenterPanel() {
            JPanel panel = new JPanel();
            panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
            Group groups = new Group();
            selections.forEach((repository, checkbox) -> groups.add(repository.group(), checkbox));
            groups.children.forEach((name, group) -> addGroup(panel, name, group, 0));
            installArrowNavigation(panel);
            JScrollPane scroll = new JScrollPane(panel);
            scroll.setPreferredSize(new Dimension(500, Math.min(480, 26 * panel.getComponentCount() + 20)));

            JLabel noMatches = new JLabel("No matching repositories");
            noMatches.setVisible(false);
            panel.add(noMatches);
            search.getDocument().addDocumentListener(new DocumentAdapter() {
                @Override
                protected void textChanged(DocumentEvent event) {
                    filterRepositories(search.getText(), noMatches);
                }
            });
            JLabel searchLabel = new JLabel("Search repositories");
            searchLabel.setLabelFor(search);
            JPanel searchBar = new JPanel(new BorderLayout(8, 0));
            searchBar.add(searchLabel, BorderLayout.WEST);
            searchBar.add(search, BorderLayout.CENTER);
            JPanel repositoryPane = new JPanel(new BorderLayout(0, 6));
            repositoryPane.add(searchBar, BorderLayout.NORTH);
            repositoryPane.add(scroll, BorderLayout.CENTER);
            JPanel content = new JPanel(new BorderLayout(12, 0));
            content.add(createPresetsPanel(), BorderLayout.WEST);
            content.add(repositoryPane, BorderLayout.CENTER);
            return content;
        }

        private void filterRepositories(String query, JLabel noMatches) {
            selections.forEach((repository, checkbox) -> checkbox.setVisible(matchesSearch(
                    repositoryKey(repository), repository.group(), query)));
            groupRows.forEach(GroupRow::refresh);
            noMatches.setVisible(selections.values().stream().noneMatch(JCheckBox::isVisible));
        }

        private JComponent createPresetsPanel() {
            presets.list().forEach(presetListModel::addElement);
            presetList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
            JButton replace = presetButton("Replace", "Set the checkboxes to this preset", PresetMode.REPLACE);
            JButton add = presetButton("Add", "Check the repositories in this preset", PresetMode.ADD);
            JButton remove = presetButton("Remove", "Uncheck the repositories in this preset", PresetMode.REMOVE);
            JPanel operations = new JPanel(new GridLayout(1, 3, 4, 0));
            operations.add(replace);
            operations.add(add);
            operations.add(remove);
            presetList.getInputMap(JComponent.WHEN_FOCUSED).put(
                    KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "replaceWithRepositoryPreset");
            presetList.getActionMap().put("replaceWithRepositoryPreset", new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent event) {
                    changeSelection(PresetMode.REPLACE);
                }
            });
            presetList.addListSelectionListener(event -> {
                if (!event.getValueIsAdjusting()) {
                    updatePresetStatus(presetList.getSelectedValue());
                }
            });

            JScrollPane scroll = new JScrollPane(presetList);
            scroll.setPreferredSize(new Dimension(185, 140));
            JButton save = new JButton("Save Preset…");
            save.addActionListener(event -> savePreset());
            JPanel footer = new JPanel(new BorderLayout(0, 4));
            footer.add(presetStatus, BorderLayout.NORTH);
            footer.add(operations, BorderLayout.CENTER);
            footer.add(save, BorderLayout.SOUTH);
            JPanel panel = new JPanel(new BorderLayout(0, 6));
            JLabel title = new JLabel("Presets");
            title.setLabelFor(presetList);
            panel.add(title, BorderLayout.NORTH);
            panel.add(scroll, BorderLayout.CENTER);
            panel.add(footer, BorderLayout.SOUTH);
            return panel;
        }

        private JButton presetButton(String text, String tooltip, PresetMode mode) {
            JButton button = new JButton(text);
            button.setToolTipText(tooltip);
            button.setEnabled(false);
            button.addActionListener(event -> changeSelection(mode));
            presetList.addListSelectionListener(event -> button.setEnabled(presetList.getSelectedValue() != null));
            return button;
        }

        private void changeSelection(PresetMode mode) {
            RepositoryPresets.Preset preset = presetList.getSelectedValue();
            if (preset == null) {
                return;
            }
            Set<String> repositories = Set.copyOf(preset.repositories);
            selections.forEach((repository, checkbox) -> checkbox.setSelected(
                    mode.selected(checkbox.isSelected(), repositories.contains(repositoryKey(repository)))));
        }

        private void updatePresetStatus(RepositoryPresets.Preset preset) {
            Set<String> missing = new LinkedHashSet<>();
            if (preset != null) {
                missing.addAll(preset.repositories);
                selections.keySet().forEach(repository -> missing.remove(repositoryKey(repository)));
            }
            presetStatus.setText(missing.isEmpty() ? "" : "Unavailable: " + missing.size());
            presetStatus.setToolTipText(missing.isEmpty() ? null : String.join(", ", missing));
        }

        private void savePreset() {
            String input = Messages.showInputDialog(project, "Preset name", "Save Preset", null);
            if (input == null || input.isBlank()) {
                return;
            }
            String name = input.strip();
            int existingIndex = -1;
            for (int index = 0; index < presetListModel.size(); index++) {
                if (presetListModel.get(index).name.equals(name)) {
                    existingIndex = index;
                    break;
                }
            }
            if (existingIndex >= 0 && Messages.showYesNoDialog(project, "Replace the saved preset “" + name + "”?",
                    "Save Preset", null) != Messages.YES) {
                return;
            }
            Set<String> selected = new LinkedHashSet<>();
            selections.forEach((repository, checkbox) -> {
                if (checkbox.isSelected()) {
                    selected.add(repositoryKey(repository));
                }
            });
            RepositoryPresets.Preset preset = presets.save(name, selected);
            if (existingIndex >= 0) {
                presetListModel.set(existingIndex, preset);
            } else {
                presetListModel.addElement(preset);
            }
            presetList.setSelectedValue(preset, true);
            updatePresetStatus(preset);
        }

        private String repositoryKey(Repository repository) {
            return projectRoot.relativize(repository.root()).toString();
        }

        @Override
        public JComponent getPreferredFocusedComponent() {
            return search;
        }

        private void installArrowNavigation(JPanel panel) {
            List<JComponent> rows = new ArrayList<>();
            for (var component : panel.getComponents()) {
                rows.add((JComponent) component);
            }
            bindArrow(search, KeyEvent.VK_DOWN, "firstRepositoryRow", () -> focusRow(rows, -1, 1));
            for (int index = 0; index < rows.size(); index++) {
                int current = index;
                JComponent row = rows.get(index);
                bindArrow(row, KeyEvent.VK_UP, "previousRepositoryRow", () -> focusRow(rows, current, -1));
                bindArrow(row, KeyEvent.VK_DOWN, "nextRepositoryRow", () -> focusRow(rows, current, 1));
                row.addFocusListener(new FocusAdapter() {
                    @Override
                    public void focusGained(FocusEvent event) {
                        panel.scrollRectToVisible(row.getBounds());
                    }
                });
            }
        }

        static int nextVisibleRow(List<? extends JComponent> rows, int current, int direction) {
            for (int index = current + direction; index >= 0 && index < rows.size(); index += direction) {
                if (rows.get(index).isVisible()) {
                    return index;
                }
            }
            return -1;
        }

        private void focusRow(List<JComponent> rows, int current, int direction) {
            int next = nextVisibleRow(rows, current, direction);
            if (next >= 0) {
                rows.get(next).requestFocusInWindow();
            } else if (direction < 0) {
                search.requestFocusInWindow();
            }
        }

        private static void bindArrow(JComponent row, int key, String action, Runnable moveFocus) {
            row.getInputMap(JComponent.WHEN_FOCUSED).put(KeyStroke.getKeyStroke(key, 0), action);
            row.getActionMap().put(action, new AbstractAction() {
                @Override
                public void actionPerformed(ActionEvent event) {
                    moveFocus.run();
                }
            });
        }

        private void addGroup(JPanel panel, String name, Group tree, int indent) {
            JCheckBox group = new JCheckBox();
            group.setBorder(BorderFactory.createEmptyBorder(0, indent, 0, 0));
            GroupRow groupRow = new GroupRow(name, group, tree.members);
            groupRows.add(groupRow);
            group.addActionListener(event -> {
                boolean selected = group.isSelected();
                tree.members.stream().filter(JCheckBox::isVisible).forEach(member -> member.setSelected(selected));
                groupRow.refresh();
            });
            panel.add(group);
            for (JCheckBox member : tree.direct) {
                member.setBorder(BorderFactory.createEmptyBorder(0, indent + 20, 0, 0));
                panel.add(member);
            }
            tree.children.forEach((child, subtree) -> addGroup(panel, child, subtree, indent + 20));
            tree.members.forEach(member -> member.addItemListener(event -> groupRow.refresh()));
            groupRow.refresh();
        }

        private record GroupRow(String name, JCheckBox checkbox, List<JCheckBox> members) {
            private void refresh() {
                List<JCheckBox> visible = members.stream().filter(JCheckBox::isVisible).toList();
                long selected = visible.stream().filter(JCheckBox::isSelected).count();
                checkbox.setVisible(!visible.isEmpty());
                checkbox.setText(name + " (" + selected + "/" + visible.size() + ")");
                checkbox.setSelected(!visible.isEmpty() && selected == visible.size());
            }
        }

        private static final class Group {
            private final Map<String, Group> children = new LinkedHashMap<>();
            private final List<JCheckBox> direct = new ArrayList<>();
            private final List<JCheckBox> members = new ArrayList<>();

            private void add(String path, JCheckBox checkbox) {
                Group current = this;
                for (String segment : path.split("/")) {
                    if (!segment.isEmpty()) {
                        current = current.children.computeIfAbsent(segment, ignored -> new Group());
                        current.members.add(checkbox);
                    }
                }
                current.direct.add(checkbox);
            }
        }

        @Override
        protected void doOKAction() {
            List<Repository> changes = selections.entrySet().stream()
                    .filter(entry -> entry.getValue().isSelected() != (entry.getKey().attachedModule() != null))
                    .map(Map.Entry::getKey)
                    .toList();
            if (!changes.isEmpty()) {
                try {
                    WriteAction.run(() -> applyChanges(changes));
                } catch (Exception error) {
                    String message = Optional.ofNullable(error.getMessage()).orElse(error.toString());
                    Messages.showErrorDialog(project, message, "Could Not Update Repositories");
                    return;
                }
            }
            super.doOKAction();
        }

        private void applyChanges(List<Repository> changes) throws Exception {
            ModifiableModuleModel model = manager.getModifiableModel();
            boolean committed = false;
            try {
                for (Repository repository : changes) {
                    if (repository.attachedModule() == null) {
                        model.loadModule(repository.moduleFile());
                    } else {
                        model.disposeModule(repository.attachedModule());
                    }
                }
                model.commit();
                committed = true;
            } finally {
                if (!committed) {
                    model.dispose();
                }
            }
        }
    }
}
