import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Shinigami Beta"
    versionCode = 7
    contentWarning = ContentWarning.SAFE
    libVersion = "1.4"

    source {
        lang = "id"
        baseUrl {
            custom("https://s2.shinigami.mx")
        }
    }

    deeplink {
        host("s2.shinigami.mx")
        path("/series/..*")
    }
}
