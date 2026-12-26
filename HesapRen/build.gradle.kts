version = 10

cloudstream {
    description = "Hesap.Ren - CloudStream hesabınız: cihazınızdaki tüm depoları, aktif tüm eklentileri ve SupEren ayarlarını buluta yedekler; sıfırlanmış veya yeni bir TV/Tablette giriş yaptığınızda hepsini tek tuşla indirip kurar. Eklentiler kendime özeldir, kullanmak isterseniz ücreti mukabilinde yardımcı olabilirim. Ulaşmak için telegramdan @adrenok kullanıcı adımla bana ulaşabilirsiniz."
    authors = listOf("gokberkeren46-creator")
    status = 1
    tvTypes = listOf("All")
    requiresResources = false
    language = "tr"
    iconUrl = "https://raw.githubusercontent.com/gokberkeren46-creator/SupEren.Dev/master/icon_hesapren.png"
}

dependencies {
    compileOnly("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    compileOnly("androidx.fragment:fragment-ktx:1.8.5")
    compileOnly("androidx.appcompat:appcompat:1.7.0")
}

android {
    namespace = "com.gokberkeren.hesapren"
}
