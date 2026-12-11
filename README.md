# GitHubFS

GitHubFS mounts a user's public GitHub repositories as a read-only file system. Repository contents are available under `/<repository>/branches/<branch>/`. Branch names containing `/` are shown with `%2F` in the mounted path.

## Run

```sh
./gradlew :app:run --args='--owner scobca'
```

The mount point defaults to `mnt`. You can pass another path as the first argument. Set `GITHUB_TOKEN` in the process environment to use authenticated GitHub API requests.

The mount root exposes a read-only virtual `.ghfs.json` file containing the mounted GitHub owner. It contains no token and is used by branch commands to discover the repository from the current directory.

Files and directories use the mount time for their access, modification, and status-change timestamps (and creation time where supported). These timestamps remain fixed until remounting; they do not represent Git commit dates or track reads.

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

File mutations on a single client instance run serially. Conflicts with external changes are returned to the caller without automatic retries. These methods are library APIs; the mounted file system remains read-only.
