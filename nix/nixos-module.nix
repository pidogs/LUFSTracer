{
  config,
  lib,
  pkgs,
  ...
}:

let
  cfg = config.lufstracer.androidDev;
in
{
  options.lufstracer.androidDev = {
    enable = lib.mkOption {
      type = lib.types.bool;
      default = true;
      description = "Enable NixOS system configuration for LUFSTracer Android CLI development.";
    };

    enableNixLd = lib.mkOption {
      type = lib.types.bool;
      default = true;
      description = "Enable programs.nix-ld so dynamically linked binaries downloaded by Gradle (such as aapt2 or toolchains) can run on NixOS.";
    };

    enableKvm = lib.mkOption {
      type = lib.types.bool;
      default = false;
      description = "Add configured users to the kvm group (useful if you later run Android emulators).";
    };

    users = lib.mkOption {
      type = lib.types.listOf lib.types.str;
      default = [ ];
      example = [ "david" ];
      description = "Local usernames to configure for Android development (e.g. kvm group membership when enableKvm is true).";
    };
  };

  config = lib.mkIf cfg.enable {
    # Note: programs.adb was removed in nixos-unstable because modern systemd
    # manages USB device permissions automatically via uaccess rules.
    environment.systemPackages = with pkgs; [
      android-tools
      jdk21
    ];

    programs.nix-ld = lib.mkIf cfg.enableNixLd {
      enable = true;
      libraries = with pkgs; [
        stdenv.cc.cc.lib
        zlib
        glibc
        ncurses
      ];
    };

    users.users = lib.mkIf (cfg.enableKvm && cfg.users != [ ]) (
      lib.genAttrs cfg.users (_: {
        extraGroups = [ "kvm" ];
      })
    );
  };
}
