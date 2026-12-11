version = 3

cloudstream {
    description = "Depo.Ren - Google Drive (kısa kod veya link) ya da kendi WebDAV / HTTP / NAS / PC sunucunuzdaki klasörlü arşivi (klasör adından otomatik TMDB poster/özet okuma, .geo özel uzantılı videoları doğrudan oynatma ve yan .srt/.vtt altyazı desteğiyle) CloudStream içinde izlemenizi sağlar. Kaynak kodlar ücretsiz olarak paylaşılmıştır, özel destek isterseniz ücretli verilecektir. insta=gokberkerenn. Ücretsiz danışmanlık için lütfen rahatsız etmeyin ‼️"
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
