# GitHubFS

GitHubFS mounts a user's public GitHub repositories as a file system. Repository contents are available under `/<repository>/branches/<branch>/`. Authenticated mounts support creating, editing, renaming and deleting regular files inside branches. Branch names containing `/` are shown with `%2F` in the mounted path.

## Run

```sh
./gradlew :app:run --args='--owner scobca'
```

The mount point defaults to `mnt`. You can pass another path as the first argument. Set `GITHUB_TOKEN` in the process environment to use authenticated GitHub API requests.

The mount root exposes a read-only virtual `.ghfs.json` file containing the mounted GitHub owner. It contains no token and is used by branch commands to discover the repository from the current directory.

Existing files and directories use the mount time for their access, modification, and status-change timestamps (and creation time where supported). Files created during the mount have local timestamps that reflect writes and `touch`; these timestamps reset on remount and do not represent Git commit dates.

## Mount a single repository or branch

Use `--repo <owner>/<repository>` to mount a repository without listing the owner's other repositories:

```sh
ghfs mnt --repo scobca/github-fs
# In another terminal
ls mnt/branches
cat mnt/branches/main/README.md
```

Add `--branch` to put the selected branch's files directly at the mount point:

```sh
ghfs project --repo scobca/github-fs --branch main --commit-mode manual
# In another terminal
cd project
cat README.md
# After editing, on a writable mount
ghfs sync
```

Pass a raw branch name such as `feat/example` to `--branch`. On a repository mount the corresponding directory is `branches/feat%2Fexample`. Use either `--owner` or `--repo`. Omitting both keeps the default owner mount.

Both layouts support automatic and manual commits. The mount process needs a token with write access to save changes. Without one, the mount is read-only. Short branch commands work from the repository or branch mount root and its subdirectories. Run `ghfs sync` anywhere inside the selected branch.

The virtual `.ghfs.json` contains the owner and any selected repository and branch. A branch with a top-level `.ghfs.json`, `.ghfs-sync` or `.ghfs-conflicts` cannot be mounted directly. Omit `--branch` to access those files through the repository layout.

## Mount a lazy Git worktree

```sh
ghfs project --repo scobca/github-fs --commit-mode git
```

This opt-in FUSE mode requires Git and an empty mount directory. It uses the default branch unless you pass `--branch` on first mount. A partial clone stores commits, trees and an index outside the mount. The GitHub Trees API supplies file sizes and modes. File contents are fetched on demand. Saving changes only updates the local workspace. The auto and manual modes are unchanged.

The workspace persists under `$XDG_DATA_HOME/ghfs/workspaces` (default `~/.local/share/ghfs/workspaces`). Remount the same path with the same arguments to resume local edits, branches and staged changes. Choose a different path for an independent checkout. The mount prints the storage path. Removing it destroys local changes and unpushed commits.

Git uses its configured HTTPS credentials for clone, lazy fetch and push. The GitHub API uses `GITHUB_TOKEN` if set. A public repository can be edited locally without a token.

### Use Git commands through ghfs

Run the installed launcher inside a Git-mode mount. The current directory, arguments, standard streams and exit code are passed through to the installed Git. Its built-in commands, global options, aliases and installed extensions are available without a fixed list.

```sh
cd project
ghfs status --short
ghfs switch -c my-change
# Edit README.md
ghfs diff -- README.md
ghfs add README.md
ghfs commit -m "Update the introduction"
ghfs log -1 --oneline
ghfs push -u origin my-change
```

From outside, use `ghfs -C project status`. Inside the mount use `ghfs help <command>` for Git help. In Git mode use the standard Git workflow, including `ghfs fetch`, `ghfs pull`, `ghfs merge`, `ghfs rebase`, `ghfs stash` and `ghfs push`. Git owns conflict resolution and the index. The REST-specific `sync` and branch shortcuts remain available on the other mounts.

The Git database is outside the visible tree. Use `ghfs` for operations on this checkout. Git commands such as `reset --hard`, `clean` and `push` have their usual effects. Commands that inspect file contents or switch revisions may fetch additional blobs. To mount a directory named after a Git command, use a path such as `./status`.

## Set up a terminal

In bash or zsh, load the setup script into the current shell:

```sh
source /path/to/github-fs/setup-ghfs.sh
ghfs --help
```

The script builds the launcher if it is missing, adds it to `PATH`, and exports `GITHUB_TOKEN`. An existing token is reused; otherwise, the script prompts with hidden input. The token is not saved to a file. These settings apply to the current terminal and its child processes; source the script again in a new terminal. After changing the application code, rebuild with `./gradlew :app:installDist`.

## Create and delete branches

Branch commands use the GitHub API directly. They do not require the file system to be mounted. The token must have `Contents: write` permission for the target repository.

```sh
./gradlew :app:run --args='create branch branch-yard feat/example --from main --owner scobca'
./gradlew :app:run --args='delete branch branch-yard feat/example --owner scobca'
```

Inside a mounted repository, omit the repository argument. Commands work from `mnt/<repository>`, its `branches` directory, a branch root, or any directory within a branch:

```sh
# After building the launcher and adding its bin directory to PATH:
cd /path/to/mnt/branch-yard/branches/main/src
ghfs create branch feat/example
ghfs delete branch feat/example
```

The owner comes from the mount's `.ghfs.json`; `--owner` overrides it. Explicit `<repository> <branch>` commands still work from any directory without a mount and use `--owner` or the default owner (`scobca`). At the owner mount root or outside a mounted repository, the short form reports an error and asks for an explicit repository. Remount GitHubFS after upgrading to expose the metadata file.

Use the installed `ghfs` launcher for commands that depend on the current directory. The Gradle `:app:run` task always uses the project root as its working directory.

`--from` is optional; creation uses the repository's default branch when it is omitted. Pass GitHub branch names such as `feat/example`, not the `%2F` form shown in the mounted file system. Deleting the default branch is refused. The mounted process caches branch listings for five minutes, so changes made by a separate CLI process may take that long to appear until remounting.

To build a `ghfs` launcher instead of using Gradle each time, run `./gradlew :app:installDist`. The launcher is generated at `app/build/install/ghfs/bin/ghfs`.

## Choose when to commit

The mount defaults to `--commit-mode auto`. With a writable token, saving a new or existing file commits it to its GitHub branch on flush, fsync or close. Synchronous writes and standalone truncation also save immediately. Editors that save by writing a temporary file and renaming it may produce multiple commits.

To group changes, start the mount in manual mode:

```sh
ghfs /path/to/mnt --owner scobca --commit-mode manual
```

In another terminal, run the installed launcher from the branch or any of its subdirectories:

```sh
cd /path/to/mnt/branch-yard/branches/main
printf 'One\n' > first.txt
printf 'Two\n' > second.txt
ghfs sync
```

`ghfs sync` commits all pending creations, edits, renames and deletions in **the current branch** together. Other branches are untouched. Repeating it with no changes creates no commit. The command writes the encoded branch name to a virtual control file at `<repository>/.ghfs-sync`. The running mount uses its own token.

**Unsynced changes live only in memory.** In manual mode even fsync and close leave changes local. Run `ghfs sync` before unmounting or quitting.

## Resolve conflicts during manual sync

If another writer changed a pending file, `ghfs sync` compares the original Git blob, your local bytes and the latest GitHub blob. Independent edits merge automatically. GitHubFS checks the resulting files against a fresh branch head and retries once. If a conflict remains, the entire batch stays local and sync exits with an error. Other branches can still sync.

For overlapping text edits, open the file in the mount and edit the sections marked `<<<<<<< LOCAL`, `||||||| BASE`, `=======` and `>>>>>>> REMOTE`. Save the desired result without the markers, then mark the file resolved:

```sh
ghfs conflicts
ghfs resolve --merged src/example.txt
ghfs sync
```

Alternatively, choose one complete version with `ghfs resolve --ours src/example.txt` or `ghfs resolve --theirs src/example.txt`. These commands replace any edits made since the conflict with the original local or remote version. Choosing a deleted side removes the file. Each resolution stays local until the next sync. Resolve all conflicts in the branch before retrying.

`ghfs conflicts` lists branch-relative paths and snapshot IDs. Inspect read-only copies in `<repository>/.ghfs-conflicts/<encoded-branch>/`, for example `1.base`, `1.local` and `1.remote`. Missing versions have no snapshot. They disappear on resolution or unmount. Pass paths to `resolve` relative to the current working directory.

Text merging uses `git merge-file --diff3` on temporary copies removed after each merge. Install Git on the mounting host to enable it. Binary data, invalid UTF-8, files over 8 MiB, differing simultaneous creations, and edit/delete conflicts require explicit resolution. If Git is unavailable, choose a side or edit the file manually. A rename is handled as changes at two paths. File/directory collisions and non-regular files still return errors. Writable manual mounts use FUSE `direct_io` so reads see merged data even when the file size stays the same. This can limit memory-mapped access. Automatic mode keeps its existing save behavior.

## Work with mounted files

Set `GITHUB_TOKEN` before mounting, with `Contents: write` permission for the target repository:

```sh
source /path/to/github-fs/setup-ghfs.sh
ghfs /path/to/mnt --owner scobca
```

In another terminal, enter an existing branch directory:

```sh
cd /path/to/mnt/branch-yard/branches/main
touch empty.txt
printf 'Hello!\n' > hello.txt
cat hello.txt
rm empty.txt hello.txt

mkdir -p test/nested
printf 'Nested file\n' > test/nested/hello.txt
rm test/nested/hello.txt
rmdir test/nested test
```

In automatic mode, new files are buffered locally, visible to reads and directory listings immediately, and committed through GitHub on `flush`/`fsync` or final close. Repeated flushes without changes create no extra commits. Writes may continue through an already open new-file handle after `fsync`; subsequent saves use the returned blob SHA to detect conflicts. Deleting a saved file creates a commit; deleting a never-saved pending file cancels its creation.

`mkdir` creates local directories without commits or placeholder files. Saving a file inside them commits its complete path, which makes the parent directories appear on GitHub. Empty directories remain visible in the current mount, including after their last file is deleted, and disappear on remount. `rmdir` removes empty directories locally; non-empty directories must be emptied first (or removed using `rm -r`, which commits the file deletions).

If saving fails, the operation reports an error and logs it in the mounting terminal. Pending data remains readable in the current mount and can be copied elsewhere or explicitly retried by opening the file for writing and synchronizing/closing it. Pending data is held in memory (up to 100 MiB per file) and is lost on unmount or process exit.

Without a token, the mount remains read-only. The mount root, repository directories, `branches`, branch roots, and `.ghfs.json` cannot be replaced or deleted through file operations. Directory renames, links, and permission changes are unsupported. Remount after upgrading to enable the new FUSE callbacks.

## Rename and move files

Inside a branch directory, use `mv` to rename a regular file or move it into an existing directory:

```sh
mv old.txt renamed.txt
mkdir -p test/nested
mv renamed.txt test/nested/renamed.txt
```

In automatic mode, renaming a saved file uses the Git Database API to remove the source path and add the destination in one commit, preserving its blob and executable mode. An existing regular destination file is replaced. Both revisions are checked against the captured branch tree, and the branch reference is updated without force; conflicts leave local names and buffers intact. If an open new file has unsynchronized edits, those edits are synchronized before its remote rename. Renaming a file that has never been saved changes only its local path; the next synchronization saves it under the new name.

Open descriptors continue to refer to their file after renaming, and readers of an overwritten destination retain its old contents until closed. Empty source directories remain local until remounting. Renaming directories is not supported. The rename callback returns `EXDEV` across repositories or branches; tools such as `mv` may then fall back to copying and deleting, which produces separate commits.

## File mutation API

The `github-client` module supports creating and deleting files through the [GitHub Contents API](https://docs.github.com/en/rest/repos/contents). Call these suspending methods from a coroutine:

```kotlin
GitHubApiClient(token = System.getenv("GITHUB_TOKEN")).use { client ->
    val file = client.createFile(
        owner = "scobca",
        repository = "branch-yard",
        branch = "feat/example",
        path = "notes/hello.txt",
        content = "Hello!\n".toByteArray(Charsets.UTF_8),
        message = "Add hello.txt",
    )

    client.deleteFile(
        owner = "scobca",
        repository = "branch-yard",
        branch = "feat/example",
        path = file.path,
        fileSha = requireNotNull(file.sha),
        message = "Delete hello.txt",
    )
}
```

The branch and commit message are required. Creation accepts raw bytes, encodes them as Base64, and returns a `RepositoryEntry` with the file's blob SHA. It creates a new file and does not overwrite existing files. Deletion requires the current blob SHA, available from `createFile` or `getDirectory`; a commit SHA is not a substitute. Each successful operation creates a commit and requires a token with `Contents: write` permission for the repository.

`updateFile` accepts the same arguments as `createFile` plus the current `fileSha` and returns updated metadata. Automatic mode uses it for edits to saved files. File mutations on a single client instance run serially. Conflicts with external changes are returned to the caller without automatic retries.

`renameFile` accepts `owner`, `repository`, `branch`, the old `path`, `newPath`, source `fileSha`, commit `message`, and optional `destinationSha` for replacement. It reuses the source blob through the [Git Trees API](https://docs.github.com/en/rest/git/trees), creates a commit based on the current head, and publishes it with a non-forced reference update. Omitting `destinationSha` requires the destination to be absent.

## Run tests and style checks

Run `./gradlew test ktlintCheck` with JDK 21 for the regular test suite and Kotlin style checks. The ktlint baselines record existing violations. New violations fail the style check.

GitHub Actions runs tests and ktlint on pull requests, pushes to `main`, and manual runs. The test job includes the FUSE integration test. To include it locally, install FUSE, enable mounting, and run:

```sh
GHFS_FUSE_TEST=1 ./gradlew test
```

The opt-in test mounts a disposable workspace twice and invokes the built launcher against a temporary local Git remote. It checks lazy reads, staging, branch switching, push and pull, merge abort, rebase conflict resolution, stash, file modes, symlinks and persistence across remounts. It requires macFUSE with `/sbin/umount` or Linux FUSE with `fusermount`.
