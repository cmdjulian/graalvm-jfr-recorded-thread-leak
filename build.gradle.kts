plugins {
    java
    application
    id("org.graalvm.buildtools.native") version "0.11.4"
}

application {
    mainClass = "ReproducerApp"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

graalvmNative {
    toolchainDetection = false
    binaries.all {
        buildArgs.addAll(
            "--enable-monitoring=heapdump,jfr",
            "--no-fallback",
            "-O0",
        )
    }
}
