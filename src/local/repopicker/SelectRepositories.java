package local.repopicker;

import local.repopicker.RepositoryLocations.DiscoveredProject;

import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.module.ModifiableModuleModel;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModifiableRootModel;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.roots.impl.ModifiableModelCommitter;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.vfs.VfsUtilCore;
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
import java.io.File;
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
import java.util.UUID;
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
        openPicker(project, Map.of());
    }

    private static void openPicker(Project project, Map<Path, Boolean> previousSelection) {
        if (project.isDisposed() || project.getBasePath() == null) {
            return;
        }
        Path projectPath = Path.of(project.getBasePath()).toAbsolutePath().normalize();
        RepositoryLocations settings = project.getService(RepositoryLocations.class);
        RepositoryLocations.Locations locations = settings.locations(projectPath);
        List<DiscoveredProject> discovered = settings.discoveredProjects();
        ModuleManager manager = ModuleManager.getInstance(project);
        Map<Path, Module> attached = new LinkedHashMap<>();
        for (Module module : manager.getModules()) {
            String moduleFile = module.getModuleFilePath();
            if (moduleFile != null && !moduleFile.isBlank()) {
                attached.put(Path.of(moduleFile).toAbsolutePath().normalize(), module);
            }
            var contentRoots = ModuleRootManager.getInstance(module).getContentRoots();
            if (contentRoots.length == 1 && contentRoots[0].isInLocalFileSystem()) {
                attached.putIfAbsent(contentRoots[0].toNioPath().toAbsolutePath().normalize(), module);
            }
        }

        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Loading Repository List", true) {
            private List<Repository> repositories = List.of();
            private Path projectRoot = projectPath;
            private IOException error;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    projectRoot = projectPath.toRealPath();
                    repositories = loadRepositories(projectRoot, discovered, locations.explicitProjects(), attached);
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
                }
                new RepositoryDialog(project, manager, projectRoot, repositories, previousSelection).show();
            }
        });
    }

    static List<DiscoveredProject> scanFolders(Path projectRoot, List<Path> folders, ProgressIndicator indicator)
            throws IOException {
        List<DiscoveredProject> discovered = new ArrayList<>();
        for (Path scanFolder : RepositoryLocations.minimalScanFolders(folders)) {
            if (Files.isDirectory(scanFolder)) {
                indicator.setText2(scanFolder.toString());
                scan(scanFolder, scanFolder, projectRoot, indicator, discovered);
            }
        }
        return discovered;
    }

    static List<Repository> loadRepositories(Path projectRoot, List<DiscoveredProject> discovered,
                                             List<Path> explicitProjects, Map<Path, Module> attached) throws IOException {
        Map<Path, Repository> repositories = new LinkedHashMap<>();
        for (DiscoveredProject entry : discovered) {
            Path folder = Path.of(entry.folder);
            if (!folder.equals(projectRoot) && Files.isDirectory(folder)) {
                List<Path> modules = entry.moduleFiles.stream().map(Path::of).filter(Files::isRegularFile).toList();
                repositories.put(folder, repository(projectRoot, folder, modules, attached, entry.group));
            }
        }
        for (Path project : explicitProjects) {
            Path folder = RepositoryLocations.normalize(project);
            if (!folder.equals(projectRoot) && Files.isDirectory(folder) && !repositories.containsKey(folder)) {
                String group = remoteGroup(folder).orElse("Individual Projects");
                repositories.put(folder, repository(projectRoot, folder, existingModuleFiles(folder), attached,
                        group));
            }
        }
        return repositories.values().stream().sorted(Comparator.comparing(Repository::group)
                .thenComparing(Repository::root)).toList();
    }

    private static void scan(Path directory, Path scanRoot, Path projectRoot, ProgressIndicator indicator,
                             List<DiscoveredProject> discovered) throws IOException {
        indicator.checkCanceled();
        if (!directory.equals(projectRoot)) {
            List<Path> modules = existingModuleFiles(directory);
            if (Files.exists(directory.resolve(".git")) || Files.isRegularFile(directory.resolve("pyproject.toml"))
                    || !modules.isEmpty()) {
                String group = directory.equals(scanRoot) || scanRoot.equals(directory.getParent())
                        ? remoteGroup(directory).orElse("Ungrouped")
                        : scanRoot.relativize(directory.getParent()).toString().replace(File.separatorChar, '/');
                discovered.add(new DiscoveredProject(directory, group, modules));
            }
        }
        List<Path> children;
        try (Stream<Path> directories = Files.list(directory)) {
            children = directories.filter(path -> !path.getFileName().toString().startsWith("."))
                    .filter(path -> !Files.isSymbolicLink(path) && Files.isDirectory(path)).toList();
        }
        for (Path child : children) {
            scan(child, scanRoot, projectRoot, indicator, discovered);
        }
    }

    private static Repository repository(Path projectRoot, Path directory, List<Path> modules,
                                         Map<Path, Module> attached, String group) {
        Path generatedModule = generatedModuleFile(projectRoot, directory);
        Set<Module> attachedModules = new LinkedHashSet<>();
        for (Path module : modules) {
            if (attached.containsKey(module)) {
                attachedModules.add(attached.get(module));
            }
        }
        if (attached.containsKey(generatedModule)) {
            attachedModules.add(attached.get(generatedModule));
        }
        if (attached.containsKey(directory)) {
            attachedModules.add(attached.get(directory));
        }
        return new Repository(directory, modules, generatedModule, List.copyOf(attachedModules), group);
    }

    private static List<Path> existingModuleFiles(Path directory) throws IOException {
        Path idea = directory.resolve(".idea");
        if (!Files.isDirectory(idea) || Files.isSymbolicLink(idea)) {
            return List.of();
        }
        try (Stream<Path> files = Files.list(idea)) {
            return files.filter(Files::isRegularFile)
                    .filter(path -> !Files.isSymbolicLink(path) && path.toString().endsWith(".iml"))
                    .sorted().toList();
        }
    }

    private static Path generatedModuleFile(Path projectRoot, Path repository) {
        String path = repositoryKey(projectRoot, repository);
        String name = repository.getFileName() == null ? "repository" : repository.getFileName().toString();
        name = name.substring(0, Math.min(60, name.length()));
        String id = UUID.nameUUIDFromBytes(path.getBytes(StandardCharsets.UTF_8)).toString().substring(0, 12);
        return projectRoot.resolve(".idea/repository-picker").resolve(name + "-" + id + ".iml");
    }

    private static String repositoryKey(Path projectRoot, Path repository) {
        return (projectRoot.getRoot().equals(repository.getRoot()) ? projectRoot.relativize(repository) : repository)
                .toString();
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

    record Repository(Path root, List<Path> moduleFiles, Path generatedModuleFile,
                      List<Module> attachedModules, String group) {
        boolean isAttached() {
            return !attachedModules.isEmpty();
        }
    }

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

        private RepositoryDialog(Project project, ModuleManager manager, Path projectRoot, List<Repository> repositories,
                                 Map<Path, Boolean> previousSelection) {
            super(project);
            this.project = project;
            this.manager = manager;
            this.projectRoot = projectRoot;
            this.presets = project.getService(RepositoryPresets.class);
            setTitle("Select Repositories");
            setOKButtonText("Apply");
            for (Repository repository : repositories) {
                Path name = repository.root().getFileName();
                JCheckBox checkbox = new JCheckBox(name == null ? repository.root().toString() : name.toString(),
                        previousSelection.getOrDefault(repository.root(), repository.isAttached()));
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

            JLabel noMatches = new JLabel(selections.isEmpty()
                    ? "No repositories listed. Scan folders or add individual projects."
                    : "No matching repositories");
            noMatches.setVisible(selections.isEmpty());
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
            JButton locations = new JButton("Search Locations…");
            locations.addActionListener(event -> editLocations());
            JButton scan = new JButton("Scan Folders");
            scan.addActionListener(event -> scanLocations());
            JPanel searchActions = new JPanel(new GridLayout(1, 0, 4, 0));
            searchActions.add(scan);
            searchActions.add(locations);
            searchBar.add(searchActions, BorderLayout.EAST);
            JPanel repositoryPane = new JPanel(new BorderLayout(0, 6));
            repositoryPane.add(searchBar, BorderLayout.NORTH);
            repositoryPane.add(scroll, BorderLayout.CENTER);
            JPanel content = new JPanel(new BorderLayout(12, 0));
            content.add(createPresetsPanel(), BorderLayout.WEST);
            content.add(repositoryPane, BorderLayout.CENTER);
            return content;
        }

        private void editLocations() {
            if (new RepositoryLocationsDialog(project, projectRoot).showAndGet()) {
                reloadPicker();
            }
        }

        private void scanLocations() {
            RepositoryLocations settings = project.getService(RepositoryLocations.class);
            List<Path> folders = settings.locations(projectRoot).scanFolders();
            ProgressManager.getInstance().run(new Task.Modal(project, "Scanning Repository Folders", true) {
                private List<DiscoveredProject> discovered;
                private IOException error;

                @Override
                public void run(ProgressIndicator indicator) {
                    try {
                        discovered = scanFolders(projectRoot, folders, indicator);
                    } catch (IOException failure) {
                        error = failure;
                    }
                }

                @Override
                public void onSuccess() {
                    if (error != null) {
                        Messages.showErrorDialog(project, error.getMessage(), "Could Not Scan Folders");
                        return;
                    }
                    settings.replaceDiscoveredProjects(discovered);
                    reloadPicker();
                }
            });
        }

        private void reloadPicker() {
            Map<Path, Boolean> previousSelection = new LinkedHashMap<>();
            selections.forEach((repository, checkbox) ->
                    previousSelection.put(repository.root(), checkbox.isSelected()));
            close(CANCEL_EXIT_CODE);
            ApplicationManager.getApplication().invokeLater(() -> openPicker(project, previousSelection));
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
            return SelectRepositories.repositoryKey(projectRoot, repository.root());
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
                    .filter(entry -> entry.getValue().isSelected() != entry.getKey().isAttached())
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
            List<ModifiableRootModel> roots = new ArrayList<>();
            boolean committed = false;
            try {
                for (Repository repository : changes) {
                    repository.attachedModules().forEach(model::disposeModule);
                }
                for (Repository repository : changes) {
                    if (!repository.isAttached()) {
                        loadRepository(model, roots, repository);
                    }
                }
                if (roots.isEmpty()) {
                    model.commit();
                } else {
                    ModifiableModelCommitter.multiCommit(roots.toArray(ModifiableRootModel[]::new), model);
                }
                committed = true;
            } finally {
                if (!committed) {
                    roots.stream().filter(root -> !root.isDisposed()).forEach(ModifiableRootModel::dispose);
                    model.dispose();
                }
            }
        }

        private static void loadRepository(ModifiableModuleModel model, List<ModifiableRootModel> roots,
                                           Repository repository) throws Exception {
            if (!repository.moduleFiles().isEmpty()) {
                for (Path moduleFile : repository.moduleFiles()) {
                    model.loadModule(moduleFile);
                }
                return;
            }
            Path moduleFile = repository.generatedModuleFile();
            if (Files.isRegularFile(moduleFile)) {
                model.loadModule(moduleFile);
                return;
            }
            Module module = model.newModule(moduleFile, "PYTHON_MODULE");
            ModifiableRootModel root = ModuleRootManager.getInstance(module).getModifiableModel();
            roots.add(root);
            root.addContentEntry(VfsUtilCore.pathToUrl(repository.root().toString()));
            root.inheritSdk();
        }
    }
}
