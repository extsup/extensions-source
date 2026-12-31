import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Luvyaa"
    versionCode = 9
    contentWarning = ContentWarning.MIXED

    deeplink {
        host("luvyaa.co")
        host("*.luvyaa.co")
        path("/komik/..*")
        path("/baca/..*")
    }

    source {
        lang = "id"
        baseUrl = "https://v7.luvyaa.co"
    }
}
