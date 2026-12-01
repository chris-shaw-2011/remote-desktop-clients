"""Update the release pins used by the Android builds."""
import concurrent.futures
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
from urllib.error import HTTPError
from urllib.request import Request, urlopen
import xml.etree.ElementTree as ET


MAVEN_REPOSITORIES = (
    "https://repo.maven.apache.org/maven2",
    "https://dl.google.com/dl/android/maven2",
)
STABLE_VERSION = re.compile(r"\d+(?:\.\d+)*(?:[-.]\d+|[a-z])?(?:[.-](?:Final|RELEASE|GA))?", re.I)
CONFIGURATION = (
    r"(?:classpath|lintChecks|lintPublish|kapt\w*|ksp\w*|"
    r"\w*(?i:api|implementation|runtimeOnly|compileOnly|annotationProcessor))"
)
PLUGIN = re.compile(
    r"""\bid\s*\(?\s*['"](?P<plugin>[\w.-]+)['"]\s*\)?\s+"""
    r"""version\s*\(?\s*['"](?P<version>[^'"]+)['"]"""
)
VARIABLE = re.compile(r"\$(?:\{(?P<braced>\w+)\}|(?P<bare>\w+))")
COORDINATE = re.compile(
    rf"""\b{CONFIGURATION}\s*\(?\s*['"](?P<group>[\w.-]+):"""
    r"""(?P<artifact>[\w.-]+):(?P<version>[^'"@]+)(?:@\w+)?['"]"""
)
MAP = re.compile(
    rf"""\b{CONFIGURATION}\s*\(?\s*group:\s*['"](?P<group>[\w.-]+)['"],\s*"""
    r"""name:\s*['"](?P<artifact>[\w.-]+)['"],\s*version:\s*['"](?P<version>[^'"]+)['"]"""
)
FAMILY = re.compile(
    rf"""\[(?P<artifacts>(?:\s*'[\w.-]+'\s*,?)+)\]\s*\.each\s*\{{\s*{CONFIGURATION}"""
    r"""\s+"(?P<group>[\w.-]+):\$it:(?P<version>[^"]+)"\s*\}"""
)


def fetch(url):
    request = Request(url, headers={"User-Agent": "ardp-dependency-upgrade"})
    token = os.environ.get("GH_TOKEN")
    if token and url.startswith("https://api.github.com/"):
        request.add_unredirected_header("Authorization", f"Bearer {token}")
    with urlopen(request, timeout=60) as response:
        return response.read()


def version_key(version):
    version = re.sub(r"[.-](Final|RELEASE|GA)$", "", version, flags=re.I)
    parts = re.findall(r"\d+|[a-z]+", version.lower())
    return tuple((0, int(part)) if part.isdigit() else (1, part) for part in parts)


def latest(versions, current):
    stable = [version for version in versions if STABLE_VERSION.fullmatch(version)]
    if not stable:
        raise ValueError(f"No stable versions found for pin {current}")
    # Numeric components sort numerically, including revisions such as zstd's -4.
    candidate = max(stable, key=version_key)
    if not STABLE_VERSION.fullmatch(current) or version_key(candidate) > version_key(current):
        return candidate
    return current


def maven_versions(module):
    group, artifact = module
    relative = f"{group.replace('.', '/')}/{artifact}/maven-metadata.xml"
    repositories = MAVEN_REPOSITORIES
    if artifact == f"{group}.gradle.plugin":
        repositories = ("https://plugins.gradle.org/m2", *repositories)
    for repository in repositories:
        try:
            metadata = ET.fromstring(fetch(f"{repository}/{relative}"))
        except HTTPError as error:
            if error.code != 404:
                raise
        else:
            return {version.text for version in metadata.findall("./versioning/versions/version") if version.text}
    raise ValueError(f"No Maven metadata for {group}:{artifact}")


def declaration_modules(match):
    fields = match.groupdict()
    if fields.get("plugin"):
        plugin = fields["plugin"]
        return [(plugin, f"{plugin}.gradle.plugin")]
    artifacts = re.findall(r"'([\w.-]+)'", fields["artifacts"]) if "artifacts" in fields else [fields["artifact"]]
    return [(fields["group"], artifact) for artifact in artifacts]


def version_location(path, match, files):
    start, end = match.span("version")
    value = match["version"]
    reference = VARIABLE.fullmatch(value)
    if not reference:
        if not re.fullmatch(r"[0-9][\w.-]*", value):
            raise ValueError(f"{path}: expected a fixed version or a simple version reference, found {value}")
        return path, start, end
    variable = reference["braced"] or reference["bare"]
    pattern = re.compile(rf"""^\s*(?:(?:ext\.|def\s+))?{variable}\s*=\s*['"]([^'"]+)['"]""", re.M)
    for candidate in dict.fromkeys((path, Path("build.gradle"))):
        if candidate in files and (pin := pattern.search(files[candidate])):
            return candidate, *pin.span(1)
    raise ValueError(f"{path}: no version assignment found for {value}")


def ardp_gradle_files():
    settings = Path("settings.gradle")
    build = Path("build.gradle")
    files = {path: path.read_text() for path in (settings, build)}
    project_dirs = dict(re.findall(
        r"""project\(['"]:([^'"]+)['"]\)\.projectDir\s*=\s*file\(['"]([^'"]+)['"]\)""",
        files[settings],
    ))
    project_dependency = re.compile(r"""\bproject\(\s*(?:path:\s*)?['"]:([^'"]+)['"]""")
    pending = ["aRDP-app"]
    while pending:
        project = pending.pop()
        directory = Path(project_dirs.get(project, project.replace(":", "/")))
        path = directory / "build.gradle"
        if not path.is_file():
            path = directory / "build.gradle.kts"
        if path in files:
            continue
        files[path] = path.read_text()
        pending.extend(project_dependency.findall(files[path]))
    return files


def gradle_updates(upgrades):
    files = ardp_gradle_files()
    pins = {}
    for path, source in files.items():
        # Preserve offsets for replacements while ignoring commented-out declarations.
        declarations = re.sub(r"/\*[\s\S]*?\*/|(?m:^[ \t]*//[^\n]*)",
                              lambda match: re.sub(r"[^\n]", " ", match[0]), source)
        for pattern in (COORDINATE, MAP, FAMILY, PLUGIN):
            for match in pattern.finditer(declarations):
                location = version_location(path, match, files)
                pins.setdefault(location, set()).update(declaration_modules(match))

    modules = sorted({module for coordinates in pins.values() for module in coordinates})
    with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
        versions = dict(zip(modules, pool.map(maven_versions, modules), strict=True))

    updated = files.copy()
    for (path, start, end), coordinates in sorted(pins.items(), reverse=True):
        # A shared pin must refer to a release published for every module it controls.
        available = set.intersection(*(versions[module] for module in coordinates))
        current = files[path][start:end]
        candidate = latest(available, current)
        if candidate == current:
            continue
        for group, artifact in coordinates:
            package = group if artifact == f"{group}.gradle.plugin" else f"{group}:{artifact}"
            upgrades.add((package, candidate))
        source = updated[path]
        updated[path] = source[:start] + candidate + source[end:]
    build = Path("build.gradle")
    updated[build] = android_build_tools_update(updated[build], upgrades)
    for path, source in updated.items():
        if source != files[path]:
            yield path, source


def android_build_tools_update(source, upgrades):
    path = Path("build.gradle")
    pin = re.search(r"properties\.get\('TOOLS_VERSION', '([\d.]+)'\)", source)
    if not pin:
        raise ValueError(f"{path}: Android build tools version not found")
    sdk = ET.fromstring(fetch("https://dl.google.com/android/repository/repository2-3.xml"))
    versions = [
        package.get("path").split(";", 1)[1]
        for package in sdk.findall("remotePackage")
        if package.get("path", "").startswith("build-tools;")
        and (package.find("channelRef") is None or package.find("channelRef").get("ref") == "channel-0")
    ]
    candidate = latest(versions, pin[1])
    if candidate != pin[1]:
        upgrades.add(("Android Build Tools", candidate))
        start, end = pin.span(1)
        return source[:start] + candidate + source[end:]
    return source


def wrapper_updates(upgrades):
    path = Path("gradle/wrapper/gradle-wrapper.properties")
    source = path.read_text()
    pin = re.search(
        r"^distributionUrl=https\\://services\.gradle\.org/distributions/gradle-([\d.]+)-(bin|all)\.zip$",
        source, flags=re.M,
    )
    if not pin:
        raise ValueError(f"{path}: expected a Gradle release distribution URL")

    release = json.loads(fetch("https://services.gradle.org/versions/current"))
    version, archive = pin.groups()
    candidate = latest([release["version"]], version)
    if candidate == version:
        return
    url = f"https://services.gradle.org/distributions/gradle-{candidate}-{archive}.zip"
    checksum = fetch(url + ".sha256").decode().strip()
    if not re.fullmatch(r"[a-fA-F0-9]{64}", checksum):
        raise ValueError(f"Invalid distribution checksum for Gradle {candidate}")

    start, end = pin.span(1)
    source = source[:start] + candidate + source[end:]
    line = f"distributionSha256Sum={checksum}"
    source, count = re.subn(r"^distributionSha256Sum=.*$", line, source, flags=re.M)
    if not count:
        source += line + "\n"
    upgrades.add(("Gradle", candidate))
    yield path, source


def github_release(repository, release="latest"):
    return json.loads(fetch(f"https://api.github.com/repos/{repository}/releases/{release}"))


def set_pin(source, name, value):
    updated, count = re.subn(rf'^({name}=")[^"]+("$)', rf'\g<1>{value}\2', source, flags=re.M)
    if count != 1:
        raise ValueError(f"Expected one {name} pin")
    return updated


def get_pin(source, name):
    return re.search(rf'^{name}="([^"]+)"$', source, flags=re.M)[1]


def github_native_update(source, repository, tag_prefix, archive_prefix, version_pin, hash_pin):
    release = github_release(repository)
    tag = release["tag_name"]
    version = tag.removeprefix(tag_prefix)
    if not tag.startswith(tag_prefix) or not STABLE_VERSION.fullmatch(version):
        raise ValueError(f"Unexpected {repository} release tag: {tag}")
    current = get_pin(source, version_pin)
    if latest([version], current) == current:
        return source

    name = f"{archive_prefix}-{version}.tar.gz"
    asset = next(asset for asset in release["assets"] if asset["name"] == name)
    digest = re.fullmatch(r"sha256:([a-f0-9]{64})", asset.get("digest") or "")
    if not digest:
        raise ValueError(f"Missing SHA-256 for {repository}/{name}")
    if archive_prefix == "freerdp":
        # Use the same release asset GitHub reports the digest for.
        source = set_pin(source, "freerdp_source_url",
                         'https://github.com/FreeRDP/FreeRDP/releases/download/${freerdp_ver}/freerdp-${freerdp_ver}.tar.gz')
    return set_pin(set_pin(source, version_pin, version), hash_pin, digest[1])


def ffmpeg_update(source):
    current = get_pin(source, "freerdp_ffmpeg_ver")
    releases = fetch("https://ffmpeg.org/download.html").decode()
    version = latest(set(re.findall(r'href="(?:https://ffmpeg\.org/)?/?releases/ffmpeg-([\d.]+)\.tar\.xz"', releases)), current)
    if version == current:
        return source

    url = f"https://ffmpeg.org/releases/ffmpeg-{version}.tar.xz"
    with tempfile.TemporaryDirectory() as directory:
        root = Path(directory)
        archive = root / "ffmpeg.tar.xz"
        signature = root / "ffmpeg.tar.xz.asc"
        key = root / "ffmpeg-devel.asc"
        archive.write_bytes(fetch(url))
        signature.write_bytes(fetch(url + ".asc"))
        key.write_bytes(fetch("https://ffmpeg.org/ffmpeg-devel.asc"))
        gpg = ["gpg", "--batch", "--homedir", directory]
        subprocess.run([*gpg, "--import", key], check=True)
        status = subprocess.check_output([*gpg, "--status-fd", "1", "--verify", signature, archive], text=True)
        fingerprint = "FCF986EA15E6E293A5644F10B4322F04D67658D8"
        if not any(line.startswith("[GNUPG:] VALIDSIG ") and line.split()[-1] == fingerprint
                   for line in status.splitlines()):
            raise ValueError("FFmpeg archive did not match the release signing key")
        with archive.open("rb") as stream:
            digest = hashlib.file_digest(stream, "sha256").hexdigest()
    return set_pin(set_pin(source, "freerdp_ffmpeg_ver", version), "freerdp_ffmpeg_hash", digest)


def native_updates(upgrades):
    path = Path("remoteClientLib/jni/libs/build-deps.conf")
    original = path.read_text()
    source = github_native_update(original, "FreeRDP/FreeRDP", "", "freerdp", "freerdp_ver", "freerdp_source_hash")
    source = github_native_update(source, "openssl/openssl", "openssl-", "openssl",
                                  "freerdp_openssl_ver", "freerdp_openssl_hash")
    source = ffmpeg_update(source)
    ndk = github_release("android/ndk")["tag_name"]
    ndk_pin = re.search(r'^freerdp_ndk_version=(?P<quote>"?)(r\d+[a-z]?)(?P=quote)$', source, re.M)
    if not ndk_pin:
        raise ValueError(f"{path}: Android NDK version not found")
    current_ndk = ndk_pin[2]
    if not re.fullmatch(r"r\d+[a-z]?", ndk):
        raise ValueError(f"Unexpected Android NDK release tag: {ndk}")
    if latest([ndk[1:]], current_ndk[1:]) != current_ndk[1:]:
        start, end = ndk_pin.span(2)
        source = source[:start] + ndk + source[end:]
        upgrades.add(("Android NDK", ndk))
    for name, pin in (("FreeRDP", "freerdp_ver"), ("OpenSSL", "freerdp_openssl_ver"),
                      ("FFmpeg", "freerdp_ffmpeg_ver")):
        version = get_pin(source, pin)
        if version != get_pin(original, pin):
            upgrades.add((name, version))
    if source != original:
        yield path, source

    bundle = github_release("iiordanov/remote-desktop-clients", "tags/dependencies")
    versions = [match[1] for asset in bundle["assets"]
                if (match := re.fullmatch(r"remote-desktop-clients-libs-(\d+)\.tar\.gz", asset["name"]))]
    path = Path("download-prebuilt-dependencies.sh")
    source = path.read_text()
    pin = re.search(r"^DEPVER=(\d+)$", source, flags=re.M)
    version = latest(versions, pin[1])
    if version != pin[1]:
        upgrades.add(("remote-desktop-clients-libs", version))
        start, end = pin.span(1)
        yield path, source[:start] + version + source[end:]


def main():
    upgrades = set()
    changes = [*gradle_updates(upgrades), *wrapper_updates(upgrades), *native_updates(upgrades)]
    for path, source in changes:
        path.write_text(source)
    if len(upgrades) == 1:
        package, version = next(iter(upgrades))
        print(f"Upgrade {package} to {version}")
    elif upgrades:
        print(f"Upgrade {len(upgrades)} dependencies\n")
        for package, version in sorted(upgrades, key=lambda upgrade: (upgrade[0].casefold(), upgrade[1])):
            print(f"- {package} to {version}")


if __name__ == "__main__":
    if sys.argv[1:] == ["--has-android-tests"]:
        project_dirs = {path.parent for path in ardp_gradle_files() if path.parent != Path(".")}
        has_tests = any(
            source.is_file()
            for project in project_dirs
            for source in (project / "src/androidTest").rglob("*")
            if source.suffix in {".java", ".kt"}
        )
        print(str(has_tests).lower())
    else:
        main()
