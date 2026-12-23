{
  description = "LUFSTracer Android development environment and NixOS module";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs =
    { self, nixpkgs }:
    let
      supportedSystems = [
        "x86_64-linux"
        "aarch64-linux"
      ];
      forAllSystems = nixpkgs.lib.genAttrs supportedSystems;

      # Matches compileSdk / targetSdk in app/build.gradle.kts
      androidPlatformVersion = "36";
      # Pin a specific version (e.g. "36.0.0") if you need strict reproducibility
      androidBuildToolsVersion = "latest";
    in
    {
      devShells = forAllSystems (
        system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config = {
              allowUnfree = true;
              android_sdk.accept_license = true;
            };
          };

          androidComposition = pkgs.androidenv.composeAndroidPackages {
            cmdLineToolsVersion = "latest";
            buildToolsVersions = [ androidBuildToolsVersion ];
            platformVersions = [ androidPlatformVersion ];
            cmakeVersions = [ "3.22.1" ];
            includeEmulator = false;
            includeSystemImages = false;
            includeSources = false;
            includeNDK = true;
            includeExtras = [ ];
          };

          androidSdk = androidComposition.androidsdk;
          # Gradle 8.x/9.x and AGP 8.x/9.x require JDK 17+; JDK 21 LTS compiles Java 11 targets cleanly
          jdk = pkgs.jdk21;
        in
        {
          default = pkgs.mkShell {
            name = "lufstracer-android-dev";

            packages = [
              androidSdk
              jdk
              pkgs.android-tools
              pkgs.gnumake
              pkgs.pkg-config
              pkgs.perl
              pkgs.cmake
              pkgs.ninja
              pkgs.nasm
            ];

            JAVA_HOME = "${jdk.home}";
            ANDROID_HOME = "${androidSdk}/libexec/android-sdk";
            ANDROID_SDK_ROOT = "${androidSdk}/libexec/android-sdk";
            FFMPEG_SRC = "${pkgs.ffmpeg_7.src}";

            shellHook = ''
              export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

              ndk_dir="$(ls -1d "$ANDROID_HOME"/ndk/* 2>/dev/null | sort -V | tail -n 1)"
              if [ -n "$ndk_dir" ]; then
                export ANDROID_NDK_ROOT="$ndk_dir"
                export ANDROID_NDK_HOME="$ndk_dir"
              fi

              cmake_bin_dir="$(ls -1d "$ANDROID_HOME"/cmake/*/bin 2>/dev/null | sort -V | tail -n 1)"
              if [ -n "$cmake_bin_dir" ]; then
                export PATH="$cmake_bin_dir:$PATH"
              fi

              # Point Gradle to the Nix-packaged aapt2 so it does not fail trying to run
              # a dynamically linked Maven binary on NixOS.
              aapt2_bin="$(ls -1d "$ANDROID_HOME"/build-tools/*/aapt2 2>/dev/null | sort -V | tail -n 1)"
              if [ -n "$aapt2_bin" ]; then
                build_tools_dir="$(dirname "$aapt2_bin")"
                export PATH="$build_tools_dir:$PATH"
                case " ''${GRADLE_OPTS:-} " in
                  *"android.aapt2FromMavenOverride="*) ;;
                  *)
                    export GRADLE_OPTS="''${GRADLE_OPTS:+$GRADLE_OPTS }-Dorg.gradle.project.android.aapt2FromMavenOverride=$aapt2_bin"
                    ;;
                esac
              fi

              if [ -f local.properties ]; then
                local_sdk="$(sed -n 's/^sdk\.dir=//p' local.properties | tail -n 1)"
                if [ -n "$local_sdk" ] && [ "$local_sdk" != "$ANDROID_HOME" ]; then
                  echo "Note: local.properties sets sdk.dir=$local_sdk (overrides ANDROID_HOME)."
                  echo "      Remove or update local.properties if you want Gradle to use the Nix SDK."
                fi
              fi

              echo "LUFSTracer Android dev shell ready"
              echo "  JAVA_HOME:    $JAVA_HOME"
              echo "  ANDROID_HOME: $ANDROID_HOME"
              [ -n "$ndk_dir" ] && echo "  NDK:          $ndk_dir"
              [ -n "$aapt2_bin" ] && echo "  aapt2:        $aapt2_bin"
            '';
          };
        }
      );

      nixosModules = {
        android-dev = ./nixos-module.nix;
        default = self.nixosModules.android-dev;
      };
    };
}
