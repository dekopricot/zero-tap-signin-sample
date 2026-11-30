plugins {
    id("com.android.application") version "9.5.3" apply false
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.21" apply false
    id("org.jetbrains.kotlin.plugin.serialization") version "2.4.21" apply false
}

buildscript {
    // AGP 9 の組み込み Kotlin は KGP 2.2 系。依存ライブラリ（googleid 等）が Kotlin 2.4 でビルドされているため揃える。
    dependencies { classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.4.21") }
}
