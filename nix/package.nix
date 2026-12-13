{
  lib,
  stdenv,
  gradle_9,
  jdk21,
  makeWrapper,
  makeDesktopItem,
  copyDesktopItems,
  librsvg,
  unzip,
  patchelf,
  libGL,
  libx11,
  fontconfig,
  ffmpeg,
  rsync,
  openssh,
  vlc,
}:

let
  jdk = jdk21;
  gradle = gradle_9.override {
    java = jdk;
    javaToolchains = [ jdk ];
  };
  root = ../.;
  # What the native Skia library links against. Skiko normally extracts it into ~/.skiko and relies on
  # LD_LIBRARY_PATH to find these; an rpath keeps LD_LIBRARY_PATH out of the ffmpeg/vlc/ssh processes the app starts.
  skikoLibs = [
    libGL
    libx11
    fontconfig
    stdenv.cc.cc.lib
  ];
  # Used when the user has none of their own on PATH.
  runtimeTools = [
    ffmpeg
    rsync
    openssh
    vlc
  ];
in
stdenv.mkDerivation (finalAttrs: {
  pname = "transcode";
  version = "1.0.0";

  src = lib.fileset.toSource {
    inherit root;
    fileset = lib.fileset.unions [
      (root + /build.gradle.kts)
      (root + /settings.gradle.kts)
      (root + /gradle.properties)
      (root + /gradle/libs.versions.toml)
      (root + /composeApp/build.gradle.kts)
      (root + /composeApp/src/jvmMain)
    ];
  };

  nativeBuildInputs = [
    gradle
    makeWrapper
    copyDesktopItems
    librsvg
    unzip
    patchelf
  ];

  mitmCache = gradle.fetchDeps {
    pkg = finalAttrs.finalPackage;
    data = ./deps.json;
  };

  __darwinAllowLocalNetworking = true;

  gradleFlags = [
    "-Dfile.encoding=utf-8"
    "-Porg.gradle.java.installations.auto-download=false"
    # nixpkgs' Gradle init scripts are not configuration-cache compatible.
    "--no-configuration-cache"
  ];
  gradleBuildTask = ":composeApp:packageUberJarForCurrentOS";
  # Record exactly what the build resolves.
  gradleUpdateTask = finalAttrs.gradleBuildTask;

  desktopItems = [
    (makeDesktopItem {
      name = "transcode";
      desktopName = "Transcode";
      genericName = "Video Transcoder";
      comment = "Queue ffmpeg transcodes on local and SSH workers and review the results";
      exec = "transcode";
      icon = "transcode";
      categories = [
        "AudioVideo"
        "Video"
      ];
      keywords = [
        "ffmpeg"
        "encode"
        "video"
        "convert"
      ];
      # AWT names the window after the main class.
      startupWMClass = "zip-sadan-transcode-MainKt";
    })
  ];

  installPhase = ''
    runHook preInstall

    install -Dm644 composeApp/build/compose/jars/transcode-*-${finalAttrs.version}.jar $out/share/transcode/transcode.jar

    mkdir -p $out/lib/transcode
    unzip -j $out/share/transcode/transcode.jar 'libskiko-*.so' -d $out/lib/transcode
    patchelf --set-rpath ${lib.makeLibraryPath skikoLibs} $out/lib/transcode/libskiko-*.so

    makeWrapper ${lib.getExe jdk} $out/bin/transcode \
      --suffix PATH : ${lib.makeBinPath runtimeTools} \
      --add-flags "-Dskiko.library.path=$out/lib/transcode" \
      --add-flags "-jar $out/share/transcode/transcode.jar"

    svg=composeApp/src/jvmMain/resources/transcode.svg
    install -Dm644 $svg $out/share/icons/hicolor/scalable/apps/transcode.svg
    for size in 16 24 32 48 64 128 256 512; do
      dir=$out/share/icons/hicolor/''${size}x''${size}/apps
      mkdir -p $dir
      rsvg-convert -w $size -h $size $svg -o $dir/transcode.png
    done

    runHook postInstall
  '';

  meta = {
    description = "Queue ffmpeg transcodes on local and SSH workers and review the results";
    mainProgram = "transcode";
    platforms = lib.platforms.linux;
    sourceProvenance = with lib.sourceTypes; [
      fromSource
      binaryBytecode # mitm cache
      binaryNativeCode # skiko
    ];
  };
})
