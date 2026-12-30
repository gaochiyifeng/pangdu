import com.google.protobuf.gradle.*

plugins {
    `java-library`
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.protobuf")
}

kotlin { jvmToolchain(17) }
// Mika core sources (Apache-2.0) are merged into src/main; license, NOTICE and the source pin are in
// app/src/main/assets/licenses/MIKA_CONTROL_*.
// RecoveryPermissions.kt is the one file modified for the host accessibility component mapping.

val traceSchemas by configurations.creating { isTransitive = false }
val extractTraceSchemas by tasks.registering(Sync::class) {
    from({ zipTree(traceSchemas.singleFile) }) {
        include("opentelemetry/proto/common/v1/common.proto", "opentelemetry/proto/resource/v1/resource.proto",
            "opentelemetry/proto/trace/v1/trace.proto", "opentelemetry/proto/collector/trace/v1/trace_service.proto")
    }
    into(layout.buildDirectory.dir("trace-schemas"))
}
sourceSets.main { proto.srcDir(extractTraceSchemas) }
protobuf {
    protoc { artifact = "com.google.protobuf:protoc:4.36.2" }
    generateProtoTasks { all().configureEach { builtins { named("java") { option("lite") } } } }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.2")
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("com.google.protobuf:protobuf-javalite:4.36.2")
    traceSchemas("io.opentelemetry.proto:opentelemetry-proto:1.11.1-alpha")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.2")
}

val knowledgeIndex by tasks.registering(JavaExec::class) {
    val resources = layout.projectDirectory.dir("src/main/resources").asFile
    val output = layout.buildDirectory.dir("generated/knowledge-index")
    inputs.dir(resources.resolve("knowledge"))
    inputs.dir(resources.resolve("skills"))
    outputs.dir(output)
    classpath = sourceSets.main.get().output.classesDirs + configurations.runtimeClasspath.get()
    mainClass.set("com.wangzan101.mika.core.knowledge.KnowledgeIndex")
    argumentProviders.add(CommandLineArgumentProvider {
        listOf(resources.absolutePath, output.get().file("knowledge/index.json").asFile.absolutePath)
    })
}
sourceSets.main { resources.srcDir(knowledgeIndex) }
