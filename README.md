# Repository Picker for PyCharm

Attach and detach local PyCharm projects by repository, group, or saved preset. The plugin targets PyCharm 2026.3.

## Install

Download `repository-picker.zip` from **Releases → Assets**. In PyCharm, open **Settings → Plugins → Install Plugin from Disk** and choose the ZIP. Open **Tools → Select Repositories**, choose projects, and click **Apply**.

The picker searches inside the open folder and alongside it. It finds Git repositories, folders with `pyproject.toml`, and projects with existing PyCharm modules. For projects without an `.iml` file, the picker stores the generated module in the current workspace’s `.idea/repository-picker` directory.

## Build locally

```bash
bash build.sh
```

The script uses `/Applications/PyCharm.app` on macOS by default. Pass a PyCharm installation directory as the first argument to use a different installation. Set `JAVAC` to the path to a JDK 25 compiler if needed. The installable ZIP is written to `build/repository-picker.zip`.

## Publish a version

Pushing a matching version tag builds the ZIP, attaches it to the GitHub Release for that tag, and publishes it to the repository’s GitHub Packages Maven registry as `io.github.karpovichart:repository-picker`.

Push a new tag once the commit with the corresponding version in `src/META-INF/plugin.xml` is on GitHub. Replace `X.Y.Z` with that version:

```bash
git tag vX.Y.Z
git push origin vX.Y.Z
```

The workflow authenticates with the repository’s built-in `GITHUB_TOKEN`.
