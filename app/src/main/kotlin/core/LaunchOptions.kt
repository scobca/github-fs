package org.scobca.app.core

import core.CommitMode
import core.configs.GitHubFsConfig
import java.nio.file.Path

data class LaunchOptions(val mountPoint: Path, val config: GitHubFsConfig, val commitMode: CommitMode = CommitMode.AUTO)
