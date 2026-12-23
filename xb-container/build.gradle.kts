// xb-container：檔案層。容器加解密（Base64＋AES-CBC）、定義檔資料夾、開檔與存檔、XTune 安裝檔匯入、官方原廠檔。
// 不帶金鑰：金鑰由使用者自己提供，存在使用者的設定資料夾（見 KeyStore）。
// commonMain＝全平台共用（檔案走 okio）；jvmMain＝桌面版與 ReX Android 的檔案安全、HTTP，以及 File 型別的介面；
// iosMain＝iPad／iPhone 的對應實作。
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("multiplatform")
}

kotlin {
    jvm { compilerOptions.jvmTarget.set(JvmTarget.JVM_17) }
    iosArm64()          // iPad 實機
    iosSimulatorArm64() // Apple Silicon Mac 上的模擬器
    applyDefaultHierarchyTemplate()
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    sourceSets {
        commonMain.dependencies {
            api(project(":xb-tune"))
            implementation(project(":xb-crypto"))
            api("com.squareup.okio:okio:3.18.2")
        }
        commonTest.dependencies { implementation(kotlin("test")) }
        jvmTest.dependencies { implementation(kotlin("test")) }
    }
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    systemProperty("xb.xtune", System.getenv("XB_XTUNE") ?: "")
    systemProperty("xb.xtune32", System.getenv("XB_XTUNE32") ?: "")
    systemProperty("xb.definitions", System.getenv("XB_DEFINITIONS") ?: File(System.getProperty("user.home"), ".local/share/xenobrex/definitions").absolutePath)
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
    }
}
