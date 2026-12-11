version = 1

cloudstream {
    description = "Kendi Sunucum - Google Drive klasörünüzdeki veya kendi WebDAV / HTTP / NAS / PC sunucunuzdaki film ve dizileri (yanındaki .srt/.vtt altyazılar ve otomatik TMDB poster/özet eşleştirmesiyle) doğrudan CloudStream içinde arayıp izlemenizi sağlar. Kaynak kodlar ücretsiz olarak paylaşılmıştır, özel destek isterseniz ücretli verilecektir. insta=gokberkerenn. Ücretsiz danışmanlık için lütfen rahatsız etmeyin ‼️"
    authors = listOf("gokberkeren46-creator")
    status = 1
    tvTypes = listOf("Movie", "TvSeries")
    requiresResources = false
    language = "tr"
    iconUrl = "https://raw.githubusercontent.com/gokberkeren46-creator/SupEren.Dev/master/icon_kendisunucum.png"
}

dependencies {
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    compileOnly("androidx.fragment:fragment-ktx:1.8.5")
    compileOnly("androidx.appcompat:appcompat:1.7.0")
}

android {
    namespace = "com.gokberkeren.kendisunucum"
}
