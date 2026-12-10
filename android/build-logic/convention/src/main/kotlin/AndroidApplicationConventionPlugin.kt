import org.gradle.api.JavaVersion
import org.gradle.api.Plugin
import org.gradle.api.Project
import org.gradle.api.artifacts.VersionCatalogsExtension
import org.gradle.kotlin.dsl.configure
import org.gradle.kotlin.dsl.getByType
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension

/**
 * application 模块通用约定（第 1 周）。
 *
 * compileSdk 36 / targetSdk 36（第 5 周收官：Android 16；公共
 * Download 写入走 MediaStore 零权限正统路径——无需也不申请
 * MANAGE_EXTERNAL_STORAGE）；minSdk 26 覆盖 97%+ 设备且
 * WorkManager / MediaStore 无兼容负担。Java/Kotlin 统一 17。
 */
class AndroidApplicationConventionPlugin : Plugin<Project> {
    override fun apply(target: Project) {
        with(target) {
            pluginManager.apply("com.android.application")
            pluginManager.apply("org.jetbrains.kotlin.android")

            extensions.configure<com.android.build.api.dsl.ApplicationExtension> {
                compileSdk = 36
                defaultConfig {
                    minSdk = 26
                    targetSdk = 36
                    // 版本从新仓库起算（简洁语义）
                    versionCode = 21
                    versionName = "0.19.2"
                    testInstrumentationRunner =
                        "androidx.test.runner.AndroidJUnitRunner"
                }
                compileOptions {
                    sourceCompatibility = JavaVersion.VERSION_17
                    targetCompatibility = JavaVersion.VERSION_17
                }
                buildTypes {
                    release {
                        // 交付"完整包"（v7.8.0 起）——关闭 R8 混淆与资源收缩，
                        // 保留全部代码、资源与 ABI，不做任何体积裁剪。
                        isMinifyEnabled = false
                        isShrinkResources = false
                        proguardFiles(
                            getDefaultProguardFile("proguard-android-optimize.txt"),
                            "proguard-rules.pro"
                        )
                    }
                }
            }
            extensions.configure<KotlinAndroidProjectExtension> {
                compilerOptions {
                    jvmTarget.set(JvmTarget.JVM_17)
                }
            }
        }
    }
}
