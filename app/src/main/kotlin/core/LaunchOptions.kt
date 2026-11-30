package org.scobca.app.core

import core.configs.GitHubFsConfig
import java.nio.file.Path

internal data class LaunchOptions(val mountPoint: Path, val config: GitHubFsConfig)
