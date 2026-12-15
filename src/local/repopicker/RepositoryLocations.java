package local.repopicker;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

@State(name = "RepositoryPickerLocations", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class RepositoryLocations implements PersistentStateComponent<RepositoryLocations.LocationState> {
    public static final class LocationState {
        public boolean configured;
        public List<String> scanFolders = new ArrayList<>();
        public List<String> explicitProjects = new ArrayList<>();
        public List<DiscoveredProject> discoveredProjects = new ArrayList<>();
    }

    public static final class DiscoveredProject {
        public String folder = "";
        public String group = "";
        public List<String> moduleFiles = new ArrayList<>();

        public DiscoveredProject() {}

        DiscoveredProject(Path folder, String group, List<Path> moduleFiles) {
            this.folder = folder.toString();
            this.group = group;
            moduleFiles.stream().map(Path::toString).forEach(this.moduleFiles::add);
        }
    }

    record Locations(List<Path> scanFolders, List<Path> explicitProjects) {}

    private LocationState state = new LocationState();

    @Override
    public LocationState getState() {
        return state;
    }

    @Override
    public void loadState(LocationState state) {
        this.state = state;
    }

    Locations locations(Path projectRoot) {
        List<Path> scanFolders = state.configured
                ? state.scanFolders.stream().map(Path::of).toList()
                : List.of(projectRoot);
        return new Locations(scanFolders, state.explicitProjects.stream().map(Path::of).toList());
    }

    void save(List<Path> scanFolders, List<Path> explicitProjects) {
        LocationState updated = new LocationState();
        updated.configured = true;
        List<Path> roots = minimalScanFolders(scanFolders);
        roots.stream().map(Path::toString).forEach(updated.scanFolders::add);
        explicitProjects.stream().map(RepositoryLocations::normalize).distinct().map(Path::toString)
                .forEach(updated.explicitProjects::add);
        state.discoveredProjects.stream()
                .filter(project -> roots.stream().anyMatch(Path.of(project.folder)::startsWith))
                .forEach(updated.discoveredProjects::add);
        state = updated;
    }

    List<DiscoveredProject> discoveredProjects() {
        return List.copyOf(state.discoveredProjects);
    }

    void replaceDiscoveredProjects(List<DiscoveredProject> projects) {
        state.discoveredProjects = new ArrayList<>(projects);
    }

    static List<Path> minimalScanFolders(List<Path> folders) {
        List<Path> roots = new ArrayList<>();
        for (Path folder : folders) {
            Path root = normalize(folder);
            if (roots.stream().noneMatch(root::startsWith)) {
                roots.removeIf(existing -> existing.startsWith(root));
                roots.add(root);
            }
        }
        return List.copyOf(roots);
    }

    static Path normalize(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException unavailable) {
            return path.toAbsolutePath().normalize();
        }
    }
}
