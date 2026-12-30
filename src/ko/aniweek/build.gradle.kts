import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

yuzono {
    name = "Aniweek"
    versionCode = 30
    contentWarning = ContentWarning.SAFE
    libVersion = "16"

    source {
        lang = "ko"
        baseUrl {
            custom("https://a101.aniweek.com")
        }
    }
}

dependencies {
    implementation(project(":lib:fireplayerextractor"))
}
