plugins {
    `java-gradle-plugin`
}

layout.buildDirectory.set(layout.projectDirectory.dir("build/gradle-${gradle.gradleVersion}"))

repositories {
    google()
    mavenCentral()
}

dependencies {
    compileOnly("com.android.tools.build:gradle-api:8.5.2")
    implementation("org.ow2.asm:asm:9.7")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<JavaCompile>().configureEach {
    options.release.set(17)
}

gradlePlugin {
    plugins {
        create("composeGuard") {
            id = "dev.mandel.compose-guard"
            implementationClass = "dev.mandel.composeguard.ComposeGuardPlugin"
        }
    }
}
