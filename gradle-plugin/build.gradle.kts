plugins {
    id("java-gradle-plugin")
    id("com.gradle.plugin-publish") version "1.3.1"
    signing
}

group = providers.gradleProperty("pluginGroup").get()
version = providers.gradleProperty("pluginVersion").get()

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

repositories {
    mavenCentral()
}

dependencies {
    testImplementation(gradleTestKit())
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

gradlePlugin {
    website.set("https://reclazz.com")
    vcsUrl.set("https://github.com/onurkat/reclazz")
    plugins {
        create("reclazz") {
            id = "com.onurkat.reclazz"
            implementationClass = "com.onurkat.reclazz.gradle.ReclazzPlugin"
            displayName = "Reclazz hot-reload Gradle plugin"
            description = "Wires the Reclazz hot-reload agent into bootRun and test, " +
                "and optionally application run, with no manual -javaagent flag."
            tags.set(listOf("hot-reload", "spring-boot", "sap-commerce", "jrebel-alternative", "java-agent"))
        }
    }
}

// The Portal publication is also uploaded to Maven Central under the same
// coordinates, so Central and the indexes that read it (mvnrepository) list each
// release. Central requires these POM fields; the Portal reads them too.
publishing {
    publications.withType<MavenPublication>().configureEach {
        pom {
            name.set("Reclazz Gradle plugin")
            description.set(
                "Wires the Reclazz hot-reload Java agent into bootRun and test, " +
                    "and optionally application run, with no manual -javaagent flag."
            )
            url.set("https://reclazz.com")
            inceptionYear.set("2026")
            licenses {
                license {
                    name.set("The Apache License, Version 2.0")
                    url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                }
            }
            developers {
                developer {
                    id.set("onurkat")
                    name.set("Onur Kat")
                    url.set("https://www.onurkat.com")
                }
            }
            scm {
                url.set("https://github.com/onurkat/reclazz")
                connection.set("scm:git:https://github.com/onurkat/reclazz.git")
                developerConnection.set("scm:git:ssh://git@github.com/onurkat/reclazz.git")
            }
        }
    }
    // A local Maven layout the Central Portal accepts as an upload bundle, as
    // for the agent and the starter.
    repositories {
        maven {
            name = "centralBundle"
            url = layout.buildDirectory.dir("central-bundle").get().asFile.toURI()
        }
    }
}

// The publish plugin signs the publications once the signing plugin is applied.
// Signing is required only when a key is configured, so the build works without one.
signing {
    isRequired = providers.gradleProperty("signing.keyId").isPresent
}

tasks.register("centralBundle", Zip::class) {
    group = "publishing"
    description = "Zips the signed Maven bundle for a Central Portal upload"
    dependsOn("publishAllPublicationsToCentralBundleRepository")
    from(layout.buildDirectory.dir("central-bundle"))
    archiveFileName.set("reclazz-gradle-plugin-${project.version}-central-bundle.zip")
    destinationDirectory.set(layout.buildDirectory)
}

tasks.test {
    dependsOn(":agent:shadowJar")
    val agentJar = project(":agent").tasks.named<org.gradle.jvm.tasks.Jar>("shadowJar").flatMap { it.archiveFile }
    inputs.file(agentJar).withPropertyName("agentJar")
    systemProperty("reclazz.agent.jar", agentJar.get().asFile.absolutePath)
    useJUnitPlatform()
    systemProperty("reclazz.plugin.version", project.version.toString())
}

tasks.processResources {
    inputs.property("pluginVersion", project.version.toString())
    filesMatching("com/onurkat/reclazz/gradle/version.properties") {
        expand("version" to project.version.toString())
    }
}

// Sources are UTF-8; a Windows runner defaults javac to windows-1252.
tasks.withType<JavaCompile>().configureEach {
    options.encoding = "UTF-8"
}

// The independently distributed clients use the same status-file and handshake contract.
sourceSets.main { java.srcDir(rootProject.file("status-protocol/src/main/java")) }
// The three launchers must resolve exactly the same Windows agent path.
sourceSets.main {
    java.srcDir(rootProject.file("maven-plugin/src/main/java"))
    java.exclude("com/onurkat/reclazz/maven/**")
}
