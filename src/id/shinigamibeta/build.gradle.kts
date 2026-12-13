import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Shinigami Beta"
    versionCode = 6
    contentWarning = ContentWarning.SAFE
    libVersion = "1.4"

    source {
        lang = "id"
        baseUrl {
            custom("https://s1.shinigami.mx")
        }
    }

    deeplink {
        host("s1.shinigami.mx")
        path("/series/..*")
    }
}
