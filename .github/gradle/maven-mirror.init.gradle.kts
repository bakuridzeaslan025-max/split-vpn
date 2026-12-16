// CI only: Maven Central answers GitHub runners with 429 Too Many Requests.
// Google's mirror of Maven Central goes first; settings.gradle.kts keeps
// its own repositories after it. The plugin portal redirects plugin
// artifacts to Maven Central, so plugins go through the mirror too.
val mirror = java.net.URI("https://maven-central.storage-download.googleapis.com/maven2/")

fun org.gradle.api.artifacts.dsl.RepositoryHandler.centralMirror() = maven {
    name = "MavenCentralGoogleMirror"
    url = mirror
    // Google Maven artifacts are not on Maven Central: skip the miss.
    content {
        excludeGroupByRegex("""androidx(\..*)?""")
        excludeGroupByRegex("""com\.android(\..*)?""")
        // Not the bare com.google.android: its annotations are on Maven Central.
        excludeGroupByRegex("""com\.google\.android\..*""")
        excludeGroupByRegex("""com\.google\.(firebase|gms)(\..*)?""")
    }
}

beforeSettings {
    pluginManagement.repositories { centralMirror() }
    dependencyResolutionManagement.repositories { centralMirror() }
}
