package local.repopicker;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.components.StoragePathMacros;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@State(name = "RepositoryPickerPresets", storages = @Storage(StoragePathMacros.WORKSPACE_FILE))
public final class RepositoryPresets implements PersistentStateComponent<RepositoryPresets.PresetState> {
    public static final class PresetState {
        public List<Preset> presets = new ArrayList<>();
    }

    public static final class Preset {
        public String name = "";
        public List<String> repositories = new ArrayList<>();

        @Override
        public String toString() {
            return name;
        }
    }

    private PresetState state = new PresetState();

    @Override
    public PresetState getState() {
        return state;
    }

    @Override
    public void loadState(PresetState state) {
        this.state = state;
    }

    List<Preset> list() {
        return List.copyOf(state.presets);
    }

    Preset save(String name, Set<String> repositories) {
        Preset preset = new Preset();
        preset.name = name;
        preset.repositories.addAll(repositories);
        for (int index = 0; index < state.presets.size(); index++) {
            if (state.presets.get(index).name.equals(name)) {
                state.presets.set(index, preset);
                return preset;
            }
        }
        state.presets.add(preset);
        return preset;
    }
}
