import org.jetbrains.intellij.platform.gradle.TestFrameworkType

plugins {
    id("org.jetbrains.kotlin.jvm") version "2.2.0"
    id("org.jetbrains.intellij.platform") version "2.13.1"
}

group = "org.jetbrains"
version = "1.0.0"

repositories {
    maven { url = uri("https://maven.aliyun.com/repository/public") }
    maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
    maven { url = uri("https://mirrors.cloud.tencent.com/nexus/repository/maven-public/") }
    mavenCentral()
    intellijPlatform {
        defaultRepositories()
    }
}

dependencies {
    intellijPlatform {
        local("D:\\JavaProgramFiles\\JetBrains\\IDEA2025.3.1.1")
        bundledPlugins("com.intellij.java", "Git4Idea")
        pluginVerifier()
        zipSigner()
        testFramework(TestFrameworkType.Platform)
    }

    // JGit
    val jgitVersion = "6.10.0.202406032230-r"
    implementation("org.eclipse.jgit:org.eclipse.jgit:$jgitVersion")
    implementation("org.eclipse.jgit:org.eclipse.jgit.ssh.apache:$jgitVersion")
    implementation("org.eclipse.jgit:org.eclipse.jgit.ssh.apache.agent:$jgitVersion")

    // Apache SSHD
    implementation("org.apache.sshd:sshd-osgi:2.13.0")

    // Jackson
    implementation("com.fasterxml.jackson.core:jackson-core:2.17.2")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.17.2")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.17.2")

    // Caffeine cache
    implementation("com.github.ben-manes.caffeine:caffeine:3.1.8")

    // SLF4J (required by JGit)
    implementation("org.slf4j:slf4j-api:2.0.13")
    runtimeOnly("org.slf4j:slf4j-jdk14:2.0.13")

    // Test
    testImplementation("junit:junit:4.13.2")
}

intellijPlatform {
    pluginConfiguration {
        id = "com.xuyuasheng.XuSettingsSync"
        name = "XuSettingsSync"
        version = project.version.toString()
        description = "Sync IntelliJ Platform IDE settings via a Git repository. Supports branch selection, merge, overwrite local/remote operations."

        ideaVersion {
            sinceBuild = "253"
            untilBuild = provider { null }
        }
    }

    signing {
        certificateChainFile = file("chain.crt").takeIf { it.exists() }
        privateKeyFile = file("private.pem").takeIf { it.exists() }
    }

    publishing {
        token = providers.environmentVariable("PUBLISH_TOKEN")
    }

    pluginVerification {
        ides {
            recommended()
        }
    }
}

kotlin {
    jvmToolchain(21)
    compilerOptions {
        freeCompilerArgs.add("-Xskip-metadata-version-check")
    }
}

tasks {
    wrapper {
        gradleVersion = "9.0"
    }
}
