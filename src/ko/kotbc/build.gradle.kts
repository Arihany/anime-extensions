import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "KOTBC"
    versionCode = 1
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ko"
        baseUrl {
            // m19.moviekor.com and k19.kormovie.com serve the same site
            custom("https://k19.kotbc2.com")
        }
    }
}

dependencies {
    implementation(project(":lib:fireplayerextractor"))
}
