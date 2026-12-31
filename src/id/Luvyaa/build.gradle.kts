import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Luvyaa"
    versionCode = 5
    contentWarning = ContentWarning.MIXED
    libVersion = "1.4"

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
