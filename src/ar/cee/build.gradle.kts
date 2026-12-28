import io.github.secozzi.gradle.api.ContentWarning

plugins {
    alias(proj.plugins.extension)
}

extension {
    name = "Cee"
    versionCode = 4
    contentWarning = ContentWarning.SAFE
}
