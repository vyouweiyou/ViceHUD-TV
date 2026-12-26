"""Build and sign the native HUD test APK with JDK 17 and Android Build Tools."""

import argparse
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from zipfile import ZipFile


PROJECT = Path(__file__).resolve().parent
LOCAL_TOOLS = Path(os.environ.get("LOCALAPPDATA", Path.home())) / "GameSub-TV"
TOOLCHAIN = LOCAL_TOOLS / "toolchain"
APK_NAME = "GameSub-TV-HDMI-Probe-0.1.0.apk"
TV_VIEW_APK_NAME = "GameSub-TV-Native-HUD-0.4.0.apk"
VEYRA = PROJECT.parent / "upstream/Veyra-LocalizationPlus"
MIN_SDK = "26"
TARGET_SDK = "34"


def run(executable, *arguments):
    subprocess.run([str(executable), *(str(arg) for arg in arguments)], check=True)


def debug_key(keytool):
    key = LOCAL_TOOLS / "probe-debug.p12"
    if not key.is_file():
        key.parent.mkdir(parents=True, exist_ok=True)
        run(keytool, "-genkeypair", "-keystore", key, "-storetype", "PKCS12",
            "-storepass", "android", "-keypass", "android", "-alias", "gamesubtv-probe",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "3650",
            "-dname", "CN=GameSub-TV local test")
    return key


def main():
    jdk_root = TOOLCHAIN / "jdk"
    java_home = os.environ.get("JAVA_HOME") or next(
        iter(sorted((path for path in jdk_root.glob("jdk*") if path.is_dir()), reverse=True)),
        jdk_root
    )
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--java-home", type=Path, default=java_home)
    parser.add_argument("--android-jar", type=Path,
                        default=TOOLCHAIN / "platform/android-34-ext12/android.jar")
    parser.add_argument("--build-tools", type=Path,
                        default=TOOLCHAIN / "build-tools/android-14")
    parser.add_argument("--out-dir", type=Path, default=PROJECT / "dist")
    parser.add_argument("--tv-view", action="store_true",
                        help="Build the separate Android TV Input Framework probe")
    args = parser.parse_args()

    java_bin = args.java_home.resolve() / "bin"
    tools = args.build_tools.resolve()
    android_jar = args.android_jar.resolve()
    apksigner = tools / "lib/apksigner.jar"
    java = java_bin / "java.exe"
    key = debug_key(java_bin / "keytool.exe")
    output = args.out_dir.resolve()
    output.mkdir(parents=True, exist_ok=True)
    manifest = PROJECT / "AndroidManifest.xml"
    sources = sorted((PROJECT / "src").rglob("*.java"))
    apk_name = APK_NAME
    if args.tv_view:
        manifest = PROJECT / "tif/AndroidManifest.xml"
        sources = sorted((PROJECT / "tif").rglob("*.java"))
        apk_name = TV_VIEW_APK_NAME

    with tempfile.TemporaryDirectory(prefix=".build-", dir=output) as temp:
        work = Path(temp)
        classes = work / "classes"
        classes.mkdir()
        run(java_bin / "javac.exe", "-J-Duser.language=en", "-encoding", "UTF-8",
            "--release", "8", "-classpath", android_jar, "-d", classes, *sources)
        class_jar = work / "classes.jar"
        run(java_bin / "jar.exe", "--create", "--file", class_jar, "-C", classes, ".")
        run(java, "-cp", tools / "lib/d8.jar", "com.android.tools.r8.D8",
            "--min-api", MIN_SDK, "--lib", android_jar, "--output", work, class_jar)

        aapt2 = tools / "aapt2.exe"
        resources = work / "resources.zip"
        run(aapt2, "compile", "--dir", PROJECT / "res", "-o", resources)
        asset_args = []
        if args.tv_view:
            assets = work / "assets"
            shutil.copytree(VEYRA / "qml/Veyra/overlay/fonts", assets / "fonts")
            shutil.copy2(VEYRA / "LICENSE", assets / "LICENSE-Veyra.txt")
            asset_args = ["-A", assets, "-0", "otf", "-0", "ttf"]
        unsigned = work / "unsigned.apk"
        linked = work / "linked.apk"
        run(aapt2, "link", "-I", android_jar, "--manifest",
            manifest, *asset_args, "--min-sdk-version", MIN_SDK,
            "--target-sdk-version", TARGET_SDK, "-o", linked, resources)
        with ZipFile(linked) as resources_apk, ZipFile(unsigned, "w") as archive:
            # Recreate local headers before alignment and signing, including assets.
            for entry in resources_apk.infolist():
                archive.writestr(entry.filename, resources_apk.read(entry),
                                 compress_type=entry.compress_type)
            archive.write(work / "classes.dex", "classes.dex")

        aligned = work / "aligned.apk"
        signed = work / apk_name
        run(tools / "zipalign.exe", "-f", "4", unsigned, aligned)
        run(java, "-jar", apksigner, "sign", "--ks", key, "--ks-key-alias", "gamesubtv-probe",
            "--ks-pass", "pass:android", "--key-pass", "pass:android",
            "--v4-signing-enabled", "false", "--out", signed, aligned)
        run(tools / "zipalign.exe", "-c", "4", signed)
        run(java, "-jar", apksigner, "verify", "--verbose", signed)
        signed.replace(output / apk_name)
    print(output / apk_name)


if __name__ == "__main__":
    main()
