# GitHubFS

GitHubFS mounts a user's public GitHub repositories as a file system. Repository contents are available under `/<repository>/branches/<branch>/`. Authenticated mounts support creating and deleting regular files inside branches. Branch names containing `/` are shown with `%2F` in the mounted path.

## Run

```sh
./gradlew :app:run --args='--owner scobca'
```

The mount point defaults to `mnt`. You can pass another path as the first argument. Set `GITHUB_TOKEN` in the process environment to use authenticated GitHub API requests.

The mount root exposes a read-only virtual `.ghfs.json` file containing the mounted GitHub owner. It contains no token and is used by branch commands to discover the repository from the current directory.

Existing files and directories use the mount time for their access, modification, and status-change timestamps (and creation time where supported). Files created during the mount have local timestamps that reflect writes and `touch`; these timestamps reset on remount and do not represent Git commit dates.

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

The owner comes from the mount's `.ghfs.json`; `--owner` overrides it. Explicit `<repository> <branch>` commands still work from any directory without a mount and use `--owner` or the default owner (`scobca`). At the mount root or outside a mounted repository, the short form reports an error and asks for an explicit repository. Remount GitHubFS after upgrading to expose the metadata file.

Use the installed `ghfs` launcher for commands that depend on the current directory. The Gradle `:app:run` task always uses the project root as its working directory.

`--from` is optional; creation uses the repository's default branch when it is omitted. Pass GitHub branch names such as `feat/example`, not the `%2F` form shown in the mounted file system. Deleting the default branch is refused. The mounted process caches branch listings for five minutes, so changes made by a separate CLI process may take that long to appear until remounting.

To build a `ghfs` launcher instead of using Gradle each time, run `./gradlew :app:installDist`. The launcher is generated at `app/build/install/ghfs/bin/ghfs`.

## Create and delete mounted files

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

New files are buffered locally, visible to reads and directory listings immediately, and committed through GitHub on `flush`/`fsync` or final close. Repeated flushes without changes create no extra commits. Writes may continue through an already open new-file handle after `fsync`; subsequent saves use the returned blob SHA to detect conflicts. Deleting a saved file creates a commit; deleting a never-saved pending file cancels its creation.

`mkdir` creates local directories without commits or placeholder files. Saving a file inside them commits its complete path, which makes the parent directories appear on GitHub. Empty directories remain visible in the current mount, including after their last file is deleted, and disappear on remount. `rmdir` removes empty directories locally; non-empty directories must be emptied first (or removed using `rm -r`, which commits the file deletions).

If saving fails, the operation reports an error and logs it in the mounting terminal. Pending data remains readable in the current mount and can be copied elsewhere or explicitly retried by opening the file for writing and synchronizing/closing it. Pending data is held in memory (up to 100 MiB per file) and is lost on unmount or process exit.

Without a token, the mount remains read-only. The mount root, repository directories, `branches`, branch roots, and `.ghfs.json` cannot be replaced or deleted through file operations. Existing files can be read, renamed, and deleted; reopening a saved file for editing, renaming directories, links, and permission changes are not supported yet. Remount after upgrading to enable the new FUSE callbacks.

## Rename and move files

Inside a branch directory, use `mv` to rename a regular file or move it into an existing directory:

```sh
mv old.txt renamed.txt
mkdir -p test/nested
mv renamed.txt test/nested/renamed.txt
```

Renaming a saved file uses the Git Database API to remove the source path and add the destination in one commit, preserving its blob and executable mode. An existing regular destination file is replaced. Both revisions are checked against the captured branch tree, and the branch reference is updated without force; conflicts leave local names and buffers intact. If an open new file has unsynchronized edits, those edits are synchronized before its remote rename. Renaming a file that has never been saved changes only its local path; the next synchronization saves it under the new name.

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

`updateFile` accepts the same arguments as `createFile` plus the current `fileSha` and returns updated metadata. FUSE uses it when an open newly created file is written again after synchronization. File mutations on a single client instance run serially. Conflicts with external changes are returned to the caller without automatic retries.

`renameFile` accepts `owner`, `repository`, `branch`, the old `path`, `newPath`, source `fileSha`, commit `message`, and optional `destinationSha` for replacement. It reuses the source blob through the [Git Trees API](https://docs.github.com/en/rest/git/trees), creates a commit based on the current head, and publishes it with a non-forced reference update. Omitting `destinationSha` requires the destination to be absent.
