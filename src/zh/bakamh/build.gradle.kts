import keiyoushi.gradle.ContentWarning

plugins {
    id("keiyoushi")
}

keiyoushi {
    name = "Baka Manhua"
    versionCode = 21
    contentWarning = ContentWarning.NSFW
    libVersion = "1.6"
    theme = "madara"

    source {
        name = "巴卡漫画"
        lang = "zh"
        baseUrl {
            custom("https://miwumh.com")
        }
    }
}

dependencies {
    implementation(project(":lib:QuickJS"))
}
