plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

java.toolchain.languageVersion = JavaLanguageVersion.of(21)

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-test")
}

tasks.test { useJUnitPlatform() }
