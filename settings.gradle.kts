rootProject.name = "ofci"

include("ofci-core", "ofci-pki", "ofci-api", "mock-transmitter")

dependencyResolutionManagement {
    repositories { mavenCentral() }
}
