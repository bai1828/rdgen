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
import re
import shutil
import urllib.parse

MARKER = "rdgen-mirror"
MIRRORS = (
    "https://maven.aliyun.com/repository/google",
    "https://maven.aliyun.com/repository/public",
    "https://maven.aliyun.com/repository/gradle-plugin",
)

# Groovy DSL and Kotlin DSL spell this differently. In a .kts script the
# lambda receiver is a MavenArtifactRepository, which has no uri() helper; the
# RepositoryHandler.maven(String) overload exists exactly for this.
GROOVY_LINE = 'maven { url "%s" } // %s'
KTS_LINE = 'maven("%s") // %s'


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
        return 0, False
    template = KTS_LINE if path.endswith(".kts") else GROOVY_LINE
    raw = read(path)
    crlf = "\r\n" in raw
    lines = raw.replace("\r\n", "\n").split("\n")
    out = []
    added = 0
    saw_block = False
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
        saw_block = True
        following = "\n".join(lines[index + 1:index + 4])
        if MARKER in following:
            continue
        indent = line[:len(line) - len(line.lstrip())] + "    "
        for mirror in MIRRORS:
            out.append(indent + template % (mirror, MARKER))
        added += len(MIRRORS)
    if added:
        write(path, "\n".join(out), crlf)
        print("  patched %s (%d entries, crlf=%s)" % (path, added, crlf))
    else:
        print("  unchanged %s" % path)
    return added, saw_block


def flutter_sdk():
    props = os.path.join("flutter", "android", "local.properties")
    if os.path.isfile(props):
        for line in read(props).lstrip("\ufeff").splitlines():
            if line.strip().startswith("flutter.sdk="):
                return line.split("=", 1)[1].strip()
    env = os.environ.get("FLUTTER_ROOT", "").strip()
    if env:
        return env
    # Last resort: the `flutter` on PATH is <sdk>/bin/flutter.
    exe = shutil.which("flutter")
    if exe:
        return os.path.dirname(os.path.dirname(os.path.realpath(exe)))
    return ""


def pub_cache():
    env = os.environ.get("PUB_CACHE", "").strip()
    if env:
        return env
    home = os.path.expanduser("~")
    for candidate in (os.path.join(home, ".pub-cache"),
                      os.path.join(os.environ.get("LOCALAPPDATA", home), "Pub", "Cache")):
        if os.path.isdir(candidate):
            return candidate
    return ""


def plugin_gradle_files():
    """Every Flutter plugin's android/build.gradle(.kts).

    A plugin resolves its own buildscript classpath (kotlin-gradle-plugin,
    AGP, ...) from the `repositories` block in its own build.gradle, not from
    the root project's allprojects block. So the plugin files have to be
    patched as well, and they live in the pub cache rather than in the
    workspace.
    """
    found = set()

    # 1. the resolved package list, when pub get has already run
    cfg = os.path.join("flutter", ".dart_tool", "package_config.json")
    if os.path.isfile(cfg):
        import json
        try:
            data = json.loads(read(cfg))
        except Exception as exc:
            print("  WARNING cannot parse %s: %s" % (cfg, exc))
            data = {}
        for pkg in data.get("packages", []):
            uri = pkg.get("rootUri") or ""
            if uri.startswith("file://"):
                root = urllib.parse.unquote(uri[len("file://"):])
                if re.match(r"^/[A-Za-z]:", root):
                    root = root[1:]
            elif uri.startswith("../") or uri.startswith("./"):
                root = os.path.join("flutter", ".dart_tool", uri)
            else:
                continue
            root = os.path.normpath(root)
            for name in ("build.gradle", "build.gradle.kts"):
                path = os.path.join(root, "android", name)
                if os.path.isfile(path):
                    found.add(path)

    # 2. the pub cache itself, so this works even before pub get
    cache = pub_cache()
    if cache:
        import glob
        for pattern in ("hosted/*/*/android/build.gradle",
                        "hosted/*/*/android/build.gradle.kts",
                        "git/*/android/build.gradle",
                        "git/*/android/build.gradle.kts"):
            for path in glob.glob(os.path.join(cache, pattern)):
                found.add(path)
    else:
        print("::warning::pub cache not found, plugin build files left unpatched")
    return sorted(found)


def main():
    targets = [
        # plugin resolution (dev.flutter.flutter-plugin-loader) + app modules
        os.path.join("flutter", "android", "settings.gradle"),
        os.path.join("flutter", "android", "build.gradle"),
        os.path.join("flutter", "android", "app", "build.gradle"),
    ]
    # The included build that failed with 429 lives in the Flutter SDK, not in
    # this workspace. Since Flutter 3.24 it is Kotlin DSL and declares its
    # repositories in settings.gradle.kts (dependencyResolutionManagement), not
    # in build.gradle - which is why patching build.gradle.gradle alone did
    # nothing and the 429 came back.
    sdk = flutter_sdk()
    if sdk:
        print("flutter sdk: %s" % sdk)
        gradle_dir = os.path.join(sdk, "packages", "flutter_tools", "gradle")
        for name in ("settings.gradle.kts", "settings.gradle",
                     "build.gradle.kts", "build.gradle"):
            targets.append(os.path.join(gradle_dir, name))
    else:
        print("::warning::flutter sdk not found, flutter_tools/gradle left "
              "unpatched and Maven Central may answer 429")

    total = 0
    saw_any = False
    for target in targets:
        added, saw = patch(target)
        total += added
        saw_any = saw_any or saw

    plugins = plugin_gradle_files()
    print("plugins: %d candidate build files" % len(plugins))
    plugin_added = 0
    for target in plugins:
        added, _ = patch(target)
        plugin_added += added
    print("gradle_mirrors: %d mirror entries inserted (%d in %d plugin files)"
          % (total + plugin_added, plugin_added, len(plugins)))
    if not saw_any and not plugins:
        raise SystemExit("gradle_mirrors: no repositories block found anywhere")


if __name__ == "__main__":
    main()
