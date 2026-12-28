package org.openstatic;

/** Filled in from pom.xml when the project is built. */
final class BuildInfo {

    static final String VERSION = "${project.version}";

    private BuildInfo() {
    }
}
