plugins {
    kotlin("jvm") version "2.3.0"
    kotlin("kapt") version "2.3.0"
    id("com.gradleup.shadow") version "9.3.0"
}

group = "ru.arc"
version = "1.0.64"
description = "ProxyARC Velocity plugin"

val arcCoreVersion = "2.7.101"

val integrationTestSourceSet = sourceSets.create("integrationTest") {
    kotlin.srcDir("src/integrationTest/kotlin")
    compileClasspath += sourceSets.main.get().output + sourceSets.test.get().output
    runtimeClasspath += sourceSets.main.get().output + sourceSets.test.get().output
}

java { toolchain { languageVersion.set(JavaLanguageVersion.of(25)) } }
kotlin { jvmToolchain(25) }

repositories {
    mavenLocal()
    maven("https://repo.rus-crafting.ru/grocermc/") {
        content {
            includeGroup("ru.ruscrafting.arc")
            includeModule("ru.ruscrafting.thirdparty", "limboapi-api")
        }
    }
    maven("https://repo.codemc.org/repository/maven-public/") {
        content { includeGroup("net.skinsrestorer") }
    }
    maven("https://repo.papermc.io/repository/maven-public/")
    maven("https://s01.oss.sonatype.org/content/repositories/snapshots/")
    maven("https://repo.minebench.de/")
    maven("https://jitpack.io")
    mavenCentral()
}

dependencies {
    implementation("ru.ruscrafting.arc:arc-core:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-logging:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-metrics:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-redis:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-velocity:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-ai:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-sql:$arcCoreVersion")
    implementation("ru.ruscrafting.arc:arc-core-telemetry:$arcCoreVersion")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-jdk8:1.10.2")

    val velocityApi = "com.velocitypowered:velocity-api:3.4.0-SNAPSHOT"
    compileOnly(velocityApi)
    testImplementation(velocityApi)
    kapt(velocityApi)
    // Byte-identical mirror of net.elytrium.limboapi:api. Velocity provides the runtime.
    val limboApi = "ru.ruscrafting.thirdparty:limboapi-api:1.1.27"
    compileOnly(limboApi) { isTransitive = false }
    testImplementation(limboApi) { isTransitive = false }
    compileOnly("net.luckperms:api:5.4")
    testImplementation("net.luckperms:api:5.4")
    compileOnly("net.skinsrestorer:skinsrestorer-api:15.12.6")
    testImplementation("net.skinsrestorer:skinsrestorer-api:15.12.6")
    compileOnly("com.gitlab.ruany:LiteBansAPI:0.5.0")
    compileOnly("com.github.NEZNAMY:TAB-API:6.1.2")
    testImplementation("com.github.NEZNAMY:TAB-API:6.1.2")

    implementation(kotlin("stdlib"))
    implementation("net.dv8tion:JDA:6.5.0") {
        exclude(group = "club.minnced", module = "opus-java")
    }
    implementation("org.telegram:telegrambots:6.9.7.1")
    implementation("org.telegram:telegrambots-abilities:6.9.7.1")
    implementation("redis.clients:jedis:5.2.0-alpha2")
    implementation("org.apache.logging.log4j:log4j-api:2.23.0")
    implementation("org.apache.logging.log4j:log4j-core:2.23.0")
    implementation("com.openai:openai-java:3.5.2")
    implementation("net.kyori:adventure-text-serializer-plain:4.17.0")
    implementation("net.kyori:adventure-text-serializer-legacy:4.17.0")
    implementation("pl.tkowalcz.tjahzi:log4j2-appender-nodep:0.9.17")
    implementation("com.fasterxml.jackson.core:jackson-databind:2.18.10")
    implementation("com.fasterxml.jackson.core:jackson-core:2.18.10")
    implementation("com.fasterxml.jackson.core:jackson-annotations:2.18.10")

    testImplementation("io.kotest:kotest-runner-junit5:6.0.7")
    testImplementation("io.kotest:kotest-assertions-core:6.0.7")
    testImplementation("io.mockk:mockk:1.14.7")
    // MockK's transitive Byte Buddy 1.15 cannot instrument Java 25 class files.
    testImplementation("net.bytebuddy:byte-buddy:1.18.8")
    testImplementation("net.bytebuddy:byte-buddy-agent:1.18.8")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")

    "integrationTestImplementation"(sourceSets.test.get().output)
    "integrationTestImplementation"("ru.ruscrafting.arc:arc-core-integration-testing:$arcCoreVersion")
    configurations["integrationTestImplementation"].extendsFrom(configurations["testImplementation"])
    configurations["integrationTestRuntimeOnly"].extendsFrom(configurations["testRuntimeOnly"])
}

val runtimeClasspathConfiguration = configurations.named("runtimeClasspath")
val loggingModuleResources =
    zipTree(
        runtimeClasspathConfiguration.map { configuration ->
            configuration.files.first { it.name.startsWith("arc-core-logging") }
        },
    )
val redisModuleResources =
    zipTree(
        runtimeClasspathConfiguration.map { configuration ->
            configuration.files.first { it.name.startsWith("arc-core-redis") }
        },
    )

// Kotest FreeSpec does not honor Jupiter's @Tag. Restrict discovery before either engine runs.
val liveRouterSpecs = "ru/arc/ai/routing/live/**"

tasks {
    processTestResources {
        from("tools/router_eval/cases.json") { into("router_eval") }
    }

    test {
        useJUnitPlatform()
        exclude(liveRouterSpecs)
    }

    register<Test>("integrationTest") {
        description = "Runs disposable MySQL integration tests in CI."
        group = "verification"
        testClassesDirs = integrationTestSourceSet.output.classesDirs
        classpath = integrationTestSourceSet.runtimeClasspath
        useJUnitPlatform()
        shouldRunAfter(test)
    }

    register<Test>("liveTest") {
        description = "Live OpenRouter integration (requires OPENROUTER_API_KEY)"
        group = "verification"
        testClassesDirs = sourceSets["test"].output.classesDirs
        classpath = sourceSets["test"].runtimeClasspath
        useJUnitPlatform()
        include(liveRouterSpecs)
        outputs.upToDateWhen { false }
        doFirst {
            check(
                System.getenv("RUN_LIVE_ROUTER_TESTS") == "true" &&
                    !System.getenv("OPENROUTER_API_KEY").isNullOrBlank(),
            ) { "liveTest requires RUN_LIVE_ROUTER_TESTS=true and OPENROUTER_API_KEY" }
        }
    }

    shadowJar {
        archiveBaseName.set("ProxyARC")
        archiveClassifier.set("")
        archiveVersion.set("")

        mergeServiceFiles()
        transform(
            com.github.jengelman.gradle.plugins.shadow.transformers
                .Log4j2PluginsCacheFileTransformer(),
        )

        exclude("META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/NOTICE")

        from(loggingModuleResources) {
            include("modules/logging.yml")
        }
        from(redisModuleResources) {
            include("modules/redis.yml")
        }
    }

    register<Copy>("copyShadowJar") {
        dependsOn(shadowJar)
        from(shadowJar.get().archiveFile)
        into(layout.projectDirectory.dir("ztarget"))
        rename { "ProxyARC.jar" }
    }

    build {
        dependsOn("copyShadowJar")
    }
}
