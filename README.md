# Repository Picker for PyCharm

Attach and detach local PyCharm projects by repository, group, or saved preset. The plugin targets PyCharm 2026.3.

## Install

In PyCharm, open **Settings → Plugins → Install Plugin from Disk** and choose the ZIP. Open **Tools → Select Repositories**, choose projects, and click **Apply**.

## Build locally

```bash
bash build.sh
```

The script uses `/Applications/PyCharm.app` on macOS by default. Pass a PyCharm installation directory as the first argument to use a different installation. Set `JAVAC` to the path to a JDK 25 compiler if needed. The installable ZIP is written to `build/repository-picker.zip`.

## Publish a version

Pushes to `main`, pull requests to `main`, and manual workflow runs build a downloadable ZIP in GitHub Actions. Pushing a matching version tag also publishes the ZIP to the repository’s GitHub Packages Maven registry as `io.github.karpovichart:repository-picker`.

For version 0.5.0, push tag `v0.5.0` once the commit with that version in `src/META-INF/plugin.xml` is on GitHub:

```bash
git tag v0.5.0
git push origin v0.5.0
```

The package file is `repository-picker-0.5.0.zip`. The workflow authenticates with the repository’s built-in `GITHUB_TOKEN`.
