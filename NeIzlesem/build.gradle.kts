version = 10

cloudstream {
    description = "Ne İzlesem - Kategori ve IMDb puanına göre yüklü sitelerinizden 3 sürpriz film/dizi önerir, seçtiğinizi direkt açar (Tam uyum için SupEren v2.0 temasını etkinleştirin). Eklentiler kendime özeldir, kullanmak isterseniz ücreti mukabilinde yardımcı olabilirim. Ulaşmak için telegramdan @adrenok kullanıcı adımla bana ulaşabilirsiniz."
    authors = listOf("gokberkeren46-creator")
    status = 1
    tvTypes = listOf("All")
    requiresResources = false
    language = "tr"
    iconUrl = "https://raw.githubusercontent.com/gokberkeren46-creator/SupEren.Dev/master/icon_neizlesem.png"
}

dependencies {
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    compileOnly("androidx.fragment:fragment-ktx:1.8.5")
    compileOnly("androidx.appcompat:appcompat:1.7.0")
}

android {
    namespace = "com.gokberkeren.neizlesem"
}
