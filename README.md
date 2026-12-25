<div align="center">

<img src="screenshots/logo.png" width="180" alt="AFFT Toolkit logo">

# AFFT Toolkit

**Android firmware tools, together in one app.**

Inspect images, extract supported firmware, and manage your workspace directly
on your Android device.

[Releases](https://github.com/soe1hom-arch/AFFT-Toolkit/releases) ·
[Test builds](https://github.com/soe1hom-arch/AFFT-Toolkit/actions/workflows/build.yml) ·
[Changelog](CHANGELOG.md) ·
[Report an issue](https://github.com/soe1hom-arch/AFFT-Toolkit/issues)

</div>

> [!IMPORTANT]
> The latest published release, **v2.3.0**, does not include the updates
> described on this page. A debug APK from GitHub Actions is a test build, not
> a new public release. Artifacts may require a GitHub login and can expire.

> [!CAUTION]
> In v2.3.0, deleting a folder containing a symbolic link to another directory
> may affect files at the link's target. This does **not** mean the app
> automatically deletes all files. The updated source avoids following links
> during deletion, but has not yet been independently validated on Android.
> Keep backups and avoid testing cleanup with important data.

## What you can do

| Tool | Purpose |
|:--|:--|
| **Payload** | Inspect and extract supported `payload.bin` packages. Incremental/delta payloads are not supported. |
| **Super** | Inspect and unpack supported dynamic partition images; create experimental repacks with an estimated layout. |
| **Filesystem** | Inspect and extract supported filesystem images, then create diagnostic repacks. |
| **Boot** | Inspect and attempt to unpack/repack supported boot-family images with `magiskboot`; create an optional diagnostic vbmeta copy. |
| **AFFT Manager** | Browse the internal filesystem workspace, manage files, and edit supported text files. |
| **Workspace and logs** | Organize projects, review operation history, and follow progress and logs. |

Availability depends on the image format, the bundled tools, and the device.


## Filesystem workspace

Extracted filesystem contents and their `fs_config` metadata are kept in the
app's private internal storage under `afft_work/filesystem/`. Open **Workspace**
in AFFT Manager to work with them without an external file manager. Each
filesystem extraction uses a new folder, so repeated extractions do not replace
earlier edits.

AFFT Manager can edit UTF-8 files up to 1 MiB, including `build.prop`, scripts,
XML and configuration files. The editor supports case-insensitive search
and indicates unsaved changes. Saving checks for conflicting changes and uses
an atomic replacement. Symbolic links, hard-linked files, binary files and
files outside the internal filesystem workspace cannot be edited this way.

For an existing regular file under `Filesystem`, long-press it and choose
**Ganti file** to select a replacement through Android's document picker.
The app backs up its previous contents before replacing it atomically; the
most recent backup can be restored by selecting the file and choosing
**Pulihkan backup**. Text saves under `Filesystem` also create a backup.
Backups are private to the app, consume storage, and are lost on uninstall.
Restore currently requires the file still to exist and restores contents using
the current file's host attributes; deletion, rename, and move are not backed
up by this feature. Backups do not establish preservation of the firmware's
original metadata or make repacks flash-ready. These additions need Android
device testing.

File properties can display the current workspace's mode, UID, GID, link count,
symlink target and available user attributes. These are host workspace values,
not proof of the original firmware's permissions, SELinux labels or
capabilities.

Exports to `Download/AFFT` are copies. AFFT checks available space and the
destination's ability to preserve required timestamps, POSIX permissions and
symbolic links. Unsupported metadata or incomplete filesystem metadata stops
the export; timestamp precision differences can also prevent a safe copy.
The source remains in the workspace. EROFS extraction attempts to save the
extractor's `fs_config`, `file_contexts`, and `fs_options` separately. Their
completeness and correct use in a repack are not verified; EROFS metadata
remains marked unavailable for repacking. Existing workspace export requires
complete metadata and can therefore reject an EROFS workspace.

The experimental filesystem screen can export one selected workspace as a
ZIP bundle to `Download/AFFT` and import it into a new workspace without
replacing the old one. Unzip the bundle, edit, add, remove or rename regular
files under `contents/`, then ZIP the bundle's **contents** back up with
`bundle/`, `metadata/`, `contents/`, and (when present) `links/` at the archive
root. Do not edit `bundle/`, `metadata/manifest`, `metadata/marker`, or
`links/`. Symlinks are stored as records in `links/`, not as normal files in
`contents/`; deleting or renaming their parent directories is not supported.
Workspaces containing hard links cannot be exported.

The bundle checks for missing or changed symlink records and missing sidecars;
these checks detect accidental changes but are not authentication. The bundle
carries available sidecars, not complete filesystem metadata.
Added, removed or renamed files may require a device-specific review and
update of `metadata/fs_config` and SELinux contexts. AFFT does not invent these
values. EXT4 repack rejects mismatched `fs_config`; EROFS repack remains
diagnostic without verified metadata. ZIP and its metadata are not
authenticated. Permissions, ownership, timestamps, capabilities, xattrs,
hard links and flash compatibility are not proven by a successful import.
Preserve the original workspace and firmware. This workflow still needs
Android-device testing.

Uninstalling the app deletes its private workspace. Keep a separate backup
before uninstalling or changing installations.

## Repack and AVB safety

> [!WARNING]
> **Filesystem, super and boot-family repacks, and modified vbmeta copies are
> not verified flash-ready images. Do not flash them.**

Filesystem repack warns when `fs_config` does not match the folder or
`file_contexts` is missing. New extractions record a diagnostic manifest.
Repack accepts only a top-level internal workspace folder with a same-name
manifest; this association does not prove that the folder's contents are
unchanged. Older extractions must be repeated. Folders moved outside the
workspace cannot currently be reassociated with their metadata. Diagnostic
repacks use the recorded EROFS or EXT4 format; EXT4 requires a matching
`fs_config` and known source image size and block size. The host-tested `make_ext4fs`
overwrites the root directory's UID, GID, mode and timestamp regardless of
the recorded metadata. F2FS repacks are not supported. The output's
superblock, and for EXT4 its logical size, are checked before export; a report
is saved beside the workspace image. The recorded image size is not proof of
device partition size. These checks do not verify the full filesystem or
flash compatibility.

The EXT4 root reset was observed with a host build of the pinned
`make_ext4fs` source; the bundled Android binary has not been independently
verified to behave identically.

Super repack estimates the device layout and does not restore original groups,
slots, partition attributes or metadata. The source checks for `lpdump`, but
it is not currently bundled, and any captured output is not applied during
repack. Boot-family repack depends on format support in the bundled
`magiskboot`; AFFT does not verify output signatures or device compatibility.
DTBO-specific editing and repacking are not established by this workflow.

The **Inspect AVB metadata** action on the boot and filesystem screens reads
standalone raw vbmeta headers or raw image AVB footers without modifying the
image. It shows unverified header fields including algorithm, flags and
rollback index. Sparse images are not supported by this check. A missing
footer does not exclude AVB metadata stored in a separate image. The check
does not verify a signature, partition contents, trusted device key, chained
vbmeta, device rollback state or flash compatibility; it does not sign images.

Complete preservation and verification of
SELinux labels, xattrs, capabilities and hardlinks are not available. The
AVB metadata is not preserved, signed or verified for the new image.

For devices with an unlocked bootloader, Boot Tools can optionally create a
separate standalone top-level vbmeta copy with verification and hashtree flags
disabled. The original is retained and AFFT does not flash either file. A
signed input is checked against its embedded key, not the device's trusted
key; unsigned input cannot be authenticated. Changing flags can invalidate
the signature and disables important protections. AFFT cannot establish
bootloader state, device compatibility, rollback requirements or the full AVB
chain. An unlocked bootloader does not guarantee that an image will boot.

Keep original images and backups, verify device-specific requirements, and
maintain a tested recovery path. Firmware modification can cause boot failure
or data loss. These workflows still need validation on real Android devices.
See the [AOSP AVB documentation](https://android.googlesource.com/platform/external/avb/+/refs/heads/main/README.md)
and [Android storage access documentation](https://developer.android.com/training/data-storage/shared/documents-files)
for the underlying verification and storage models. A reported
[EROFS permission failure](https://xdaforums.com/t/bootloop-due-to-permission-denied-error-with-custom-product-erofs-partition.4668823/)
illustrates why successful repacking alone does not establish bootability.

## Getting a test build

Test APKs, when available, are provided as `app-debug-apk` artifacts on the
[GitHub Actions build page](https://github.com/soe1hom-arch/AFFT-Toolkit/actions/workflows/build.yml).
Open a successful run for the desired commit and download its artifact.

A debug APK may be signed with a different key from the released APK and may
not install over it. **Back up your data before uninstalling:** removing the
existing app also removes its private workspace. Never rely on Android backup
alone to preserve firmware work.

| Requirement | |
|:--|:--|
| Android | 8.0 (API 26) or later |
| Architecture | ARM64 / AArch64 |
| Memory | 4 GB minimum; 6 GB or more recommended |
| Storage | 10 GB or more recommended, depending on image size |

## Screenshots

<div align="center">
<img src="screenshots/main.png" width="45%" alt="AFFT Toolkit home">
<img src="screenshots/filemanager.png" width="45%" alt="AFFT Manager">
<br>
<img src="screenshots/filesystem.png" width="45%" alt="Filesystem tools">
<img src="screenshots/boot.png" width="45%" alt="Boot tools">
</div>

## Privacy and backups

Firmware processing uses local device resources. Firmware images and generated
files can contain sensitive information, so keep backups in a secure place.
Android backup may exclude application data and files.

## Credits and licenses

AFFT Toolkit uses third-party tools and libraries, including
[payload-dumper-go](https://github.com/ssut/payload-dumper-go/tree/a51234eaead276ff3d8b8c4c439c51c7f46a96a8),
[AOSP liblp](https://android.googlesource.com/platform/system/core/),
[Magisk](https://github.com/topjohnwu/Magisk),
[Apache Commons Compress](https://commons.apache.org/proper/commons-compress/),
[EROFS Tools](https://github.com/sekaiacg/erofs-tools/tree/4f5d6efc225cf90064a8196b1412692fb89e1e69),
[e2fsprogs](https://github.com/tytso/e2fsprogs/tree/25ad8a431331b4d1d444a70b6079456cc612ac40),
[XZ](https://github.com/tukaani-project/xz/tree/v5.4.6),
[Zstandard](https://github.com/facebook/zstd/tree/v1.5.5),
[Inter](https://github.com/rsms/inter), and
[JetBrains Mono](https://github.com/JetBrains/JetBrainsMono).
See [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md) for licenses, source
details and unresolved binary provenance.

AFFT Toolkit is available under the [Apache License 2.0](LICENSE); see
[NOTICE](NOTICE) for applicable notices.
