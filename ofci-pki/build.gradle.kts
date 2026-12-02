plugins {
    `java-library`
    application
}

dependencies {
    api(libs.bouncycastle.pkix)

    testImplementation(kotlin("test"))
    testImplementation(libs.kotest.assertions)
    testImplementation(platform("org.junit:junit-bom:5.13.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

application {
    mainClass.set("io.github.gharachide.ofci.pki.DevPkiKt")
}
