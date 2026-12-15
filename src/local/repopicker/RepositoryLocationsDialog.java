package local.repopicker;

import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;

import javax.swing.DefaultListModel;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GridLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

final class RepositoryLocationsDialog extends DialogWrapper {
    private final Project project;
    private final Path projectRoot;
    private final RepositoryLocations settings;
    private final DefaultListModel<Path> scanFolders = new DefaultListModel<>();
    private final DefaultListModel<Path> explicitProjects = new DefaultListModel<>();

    RepositoryLocationsDialog(Project project, Path projectRoot) {
        super(project);
        this.project = project;
        this.projectRoot = projectRoot;
        settings = project.getService(RepositoryLocations.class);
        RepositoryLocations.Locations locations = settings.locations(projectRoot);
        locations.scanFolders().forEach(scanFolders::addElement);
        locations.explicitProjects().forEach(explicitProjects::addElement);
        setTitle("Repository Search Locations");
        setOKButtonText("Save");
        init();
    }

    @Override
    protected JComponent createCenterPanel() {
        JPanel panel = new JPanel(new GridLayout(2, 1, 0, 12));
        panel.add(createList("Folders to scan", "Search recursively. Parent folders cover their nested paths.",
                scanFolders, true));
        panel.add(createList("Individual project folders", "Include these folders directly.", explicitProjects, false));
        return panel;
    }

    private JComponent createList(String title, String hint, DefaultListModel<Path> model, boolean recursive) {
        JList<Path> folders = new JList<>(model);
        JScrollPane scroll = new JScrollPane(folders);
        scroll.setPreferredSize(new Dimension(560, 105));
        JButton add = new JButton("Add Folders…");
        add.addActionListener(event -> chooseFolders(title, model, recursive));
        JButton remove = new JButton("Remove");
        remove.setEnabled(false);
        folders.addListSelectionListener(event -> remove.setEnabled(!folders.isSelectionEmpty()));
        remove.addActionListener(event -> {
            int[] indices = folders.getSelectedIndices();
            for (int index = indices.length - 1; index >= 0; index--) {
                model.remove(indices[index]);
            }
        });
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.LEADING, 4, 0));
        buttons.add(add);
        buttons.add(remove);
        JLabel label = new JLabel(title);
        label.setLabelFor(folders);
        JPanel heading = new JPanel(new BorderLayout(0, 2));
        heading.add(label, BorderLayout.NORTH);
        heading.add(new JLabel(hint), BorderLayout.CENTER);
        JPanel panel = new JPanel(new BorderLayout(0, 4));
        panel.add(heading, BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(buttons, BorderLayout.SOUTH);
        return panel;
    }

    private void chooseFolders(String title, DefaultListModel<Path> model, boolean recursive) {
        var descriptor = FileChooserDescriptorFactory.createMultipleFoldersDescriptor().withTitle(title);
        FileChooser.chooseFiles(descriptor, project, null, selected -> addFolders(model, recursive,
                selected.stream().map(folder -> RepositoryLocations.normalize(folder.toNioPath())).toList()));
    }

    private void addFolders(DefaultListModel<Path> model, boolean recursive, List<Path> paths) {
        if (recursive) {
            List<Path> folders = new ArrayList<>(Collections.list(model.elements()));
            folders.addAll(paths);
            List<Path> roots = RepositoryLocations.minimalScanFolders(folders);
            model.clear();
            roots.forEach(model::addElement);
        } else {
            paths.stream().filter(path -> !path.equals(projectRoot) && !model.contains(path))
                    .forEach(model::addElement);
        }
    }

    @Override
    protected void doOKAction() {
        settings.save(Collections.list(scanFolders.elements()), Collections.list(explicitProjects.elements()));
        super.doOKAction();
    }
}
