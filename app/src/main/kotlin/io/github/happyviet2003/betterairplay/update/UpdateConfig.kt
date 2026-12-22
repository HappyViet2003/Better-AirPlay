package io.github.happyviet2003.betterairplay.update

import io.github.happyviet2003.betterairplay.BuildConfig
import io.github.happyviet2003.betterairplay.core.update.GitHubReleaseSource

/** Woher Updates kommen und welche Version als installiert gilt. Nur der Debug-Build ändert das. */
internal object UpdateConfig {
    var baseUrl: String = GitHubReleaseSource.API_URL
    var installedVersion: String = BuildConfig.VERSION_NAME
}
