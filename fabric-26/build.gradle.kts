plugins {
    id("net.fabricmc.fabric-loom")
    id("com.gradleup.shadow")
}

dependencies {
    minecraft("com.mojang:minecraft:26.4.1")
    implementation("net.fabricmc:fabric-loader:0.20.1")
    implementation("net.fabricmc.fabric-api:fabric-api:0.170.1+26.4.1")
    implementation("net.fabricmc:fabric-language-kotlin:1.14.2+kotlin.2.4.21")

    implementation(project(":core"))
    shadow(project(":core"))
}

tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("fabric.mod.json") {
        expand("version" to project.version)
    }
}

tasks.shadowJar {
    archiveBaseName.set("peyajCustomDisc-Fabric-26")
    archiveClassifier.set("")
    archiveVersion.set(project.version.toString())

    configurations = listOf(project.configurations.getByName("shadow"))

    exclude("natives/win*/**")
    exclude("natives/darwin*/**")
    exclude("natives/mac*/**")
    exclude("org/slf4j/**")
    exclude("META-INF/services/org.slf4j.*")
    exclude("org/apache/commons/lang3/**")
    exclude("org/apache/commons/io/**")
    exclude("org/apache/commons/codec/**")
    exclude("kotlin/**")
    exclude("kotlinx/**")
    exclude("META-INF/versions/**/kotlin/**")
    exclude("META-INF/versions/**/kotlinx/**")
    exclude("_COROUTINE/**")
    exclude("jakarta/servlet/resources/**")
    exclude("javax/servlet/resources/**")
    exclude("module-info.class")
    exclude("META-INF/versions/**/module-info.class")
}

tasks.build {
    dependsOn(tasks.shadowJar)
}
