{
  description = "Transcode";
  inputs = {
    nixpkgs = {
      url = "github:NixOS/nixpkgs/nixos-26.11";
    };
    systems = {
      url = "github:nix-systems/default";
    };
    flake-utils = {
      url = "github:numtide/flake-utils";
      inputs.systems.follows = "systems";
    };
  };

  outputs =
    { nixpkgs, flake-utils, ... }:
    flake-utils.lib.eachDefaultSystem (
      system:
      let
        pkgs = import nixpkgs {
          inherit system;
        };
        # Nix binaries find their libraries through RPATH. An inherited LD_LIBRARY_PATH (the JVM one below, or one
        # prepended by a wrapper from another nixpkgs) can load a library built against a newer glibc and stop them
        # from starting, so these run without it. `exec` keeps the pid, which the encode scripts rely on.
        withoutLdPath =
          pkg: names:
          map (
            name:
            pkgs.writeShellScriptBin name ''
              unset LD_LIBRARY_PATH
              exec ${pkgs.lib.getExe' pkg name} "$@"
            ''
          ) names;
      in
      {
        packages = rec {
          transcode = pkgs.callPackage ./nix/package.nix { };
          default = transcode;
        };

        devShells.default = pkgs.mkShell {
          packages =
            with pkgs;
            [
              jdk21
              rsync
            ]
            ++ withoutLdPath ffmpeg [
              "ffmpeg"
              "ffprobe"
            ]
            ++ withoutLdPath vlc [ "vlc" ];
          JAVA_HOME = pkgs.jdk21.home;
          LD_LIBRARY_PATH = pkgs.lib.makeLibraryPath (
            with pkgs;
            [
              libgcc.lib
              zlib.static
              glfw3-minecraft
              libGL
              alsa-lib
              expat
              mesa
              libxkbcommon
              freetype
              fontconfig
              glib
              libxcb
              libappindicator
              systemdLibs
              zlib
              libxi
              libxrandr
              libxfixes
              libxext
              libxdamage
              libxcomposite
              libxrender
              libxtst
              libx11
              libxt
              libxinerama
              cairo
              pango
              gtk3-x11
              libdrm
              cups
              at-spi2-atk
              lzo
              dbus
              nspr
              nss
              fuse
              fuse3
              mimalloc

            ]
          );
        };
      }
    );
}
