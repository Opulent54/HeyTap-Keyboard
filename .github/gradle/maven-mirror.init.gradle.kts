import org.gradle.api.artifacts.repositories.MavenArtifactRepository

// GitHub Actions and shared cloud IPs periodically hit HTTP 429 from repo.maven.apache.org.
// Route Maven Central requests through Google's official GCS Maven Central mirror while
// keeping google(), gradlePluginPortal(), and JitPack intact (never adding repos to empty
// project.repositories, which would disable settings-level repositories).
val gcsMirror = "https://maven-central.storage-download.googleapis.com/maven2/"

fun rewriteCentralToMirror(repos: RepositoryHandler) {
    repos.withType(MavenArtifactRepository::class.java).configureEach {
        if (url.toString().startsWith("https://repo.maven.apache.org/maven2")) {
            setUrl(gcsMirror)
        }
    }
}

gradle.beforeSettings {
    pluginManagement {
        repositories {
            maven {
                name = "GoogleMavenCentralMirror"
                url = uri(gcsMirror)
            }
            google()
            gradlePluginPortal()
        }
    }
}

gradle.settingsEvaluated {
    rewriteCentralToMirror(pluginManagement.repositories)
    rewriteCentralToMirror(dependencyResolutionManagement.repositories)
}

gradle.projectsEvaluated {
    allprojects {
        if (buildscript.repositories.isNotEmpty()) {
            rewriteCentralToMirror(buildscript.repositories)
        }
        if (repositories.isNotEmpty()) {
            rewriteCentralToMirror(repositories)
        }
    }
}
