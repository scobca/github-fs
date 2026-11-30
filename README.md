# GitHubFS

GitHubFS mounts a user's public GitHub repositories as a read-only file system. Repository contents are available under `/<repository>/branches/<branch>/`. Branch names containing `/` are shown with `%2F` in the mounted path.

## Run

```sh
./gradlew :app:run --args='--owner scobca'
```

The mount point defaults to `mnt`. You can pass another path as the first argument. Set `GITHUB_TOKEN` in the process environment to use authenticated GitHub API requests.

## Create and delete branches

Branch commands use the GitHub API directly. They do not require the file system to be mounted. The token must have `Contents: write` permission for the target repository.

```sh
./gradlew :app:run --args='create branch branch-yard feat/example --from main --owner scobca'
./gradlew :app:run --args='delete branch branch-yard feat/example --owner scobca'
```

`--from` is optional; creation uses the repository's default branch when it is omitted. Pass GitHub branch names such as `feat/example`, not the `%2F` form shown in the mounted file system. Deleting the default branch is refused. The mounted process caches branch listings for five minutes, so changes made by a separate CLI process may take that long to appear until remounting.

To build a `ghfs` launcher instead of using Gradle each time, run `./gradlew :app:installDist`. The launcher is generated at `app/build/install/ghfs/bin/ghfs`.
