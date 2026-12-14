"""Prepend Maven mirrors to the Gradle builds of a RustDesk workspace.

repo.maven.apache.org answers 429 (Too Many Requests) to shared GitHub runners
often enough that `:gradle:compileGroovy` dies while resolving javawriter/asm,
long before any project code is compiled.

Injecting repositories globally through an init script does NOT work here: it
declares project repositories in builds that configure
dependencyResolutionManagement, and Gradle aborts with

    Build was configured to prefer settings repositories over project
    repositories but repository 'maven' was added by settings file

So only the `repositories {` blocks that already exist are touched: the mirrors
are prepended to them and the original entries stay afterwards as a fallback.
Nothing new is declared, so no repository mode is violated.

Idempotent: every inserted line carries the marker comment.
"""

import io
import os

MARKER = "rdgen-mirror"
MIRRORS = (
    "https://maven.aliyun.com/repository/google",
    "https://maven.aliyun.com/repository/public",
    "https://maven.aliyun.com/repository/gradle-plugin",
)


def read(path):
    return io.open(path, encoding="utf-8", newline="").read()


def write(path, text, crlf):
    if crlf:
        text = text.replace("\n", "\r\n")
    io.open(path, "w", encoding="utf-8", newline="").write(text)


def patch(path):
    """Insert the mirror block after every `repositories {` line in the file."""
    if not os.path.isfile(path):
        print("  skip (missing) %s" % path)
        return 0
    raw = read(path)
    crlf = "\r\n" in raw
    lines = raw.replace("\r\n", "\n").split("\n")
    out = []
    added = 0
    for index, line in enumerate(lines):
        out.append(line)
        stripped = line.strip()
        if not stripped.startswith("repositories") or not stripped.endswith("{"):
            # Single-line `repositories { mavenCentral() }` is not used by the
            # Gradle files we care about; reporting it keeps a future upstream
            # change visible instead of silently skipping it.
            if stripped.startswith("repositories") and "{" in stripped:
                print("  WARNING single-line form left alone in %s: %s"
                      % (path, stripped))
            continue
        following = "\n".join(lines[index + 1:index + 4])
        if MARKER in following:
            continue
        indent = line[:len(line) - len(line.lstrip())] + "    "
        for mirror in MIRRORS:
            out.append('%smaven { url "%s" } // %s' % (indent, mirror, MARKER))
        added += len(MIRRORS)
    if added:
        write(path, "\n".join(out), crlf)
        print("  patched %s (%d entries, crlf=%s)" % (path, added, crlf))
    else:
        print("  unchanged %s" % path)
    return added


def flutter_sdk():
    props = os.path.join("flutter", "android", "local.properties")
    if os.path.isfile(props):
        for line in read(props).lstrip("\ufeff").splitlines():
            if line.strip().startswith("flutter.sdk="):
                return line.split("=", 1)[1].strip()
    return os.environ.get("FLUTTER_ROOT", "")


def main():
    targets = [
        # plugin resolution (dev.flutter.flutter-plugin-loader) + app modules
        os.path.join("flutter", "android", "settings.gradle"),
        os.path.join("flutter", "android", "build.gradle"),
        os.path.join("flutter", "android", "app", "build.gradle"),
    ]
    # The included build that failed with 429 lives in the Flutter SDK, not in
    # this workspace.
    sdk = flutter_sdk()
    if sdk:
        print("flutter sdk: %s" % sdk)
        targets += [
            os.path.join(sdk, "packages", "flutter_tools", "gradle", "build.gradle"),
            os.path.join(sdk, "packages", "flutter_tools", "gradle", "settings.gradle"),
        ]
    else:
        print("WARNING flutter sdk not found, flutter_tools/gradle left unpatched")

    total = 0
    for target in targets:
        total += patch(target)
    print("gradle_mirrors: %d mirror entries inserted" % total)


if __name__ == "__main__":
    main()
