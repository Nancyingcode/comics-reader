plugins { application }
repositories {
    mavenCentral()
    google()
}
dependencies { implementation("com.tencent.tinker:tinker-patch-lib:1.9.15.5") }
application { mainClass.set("ReaderPatch") }
java { toolchain { languageVersion.set(JavaLanguageVersion.of(17)) } }

tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-Xlint:deprecation,unchecked,rawtypes")
}
