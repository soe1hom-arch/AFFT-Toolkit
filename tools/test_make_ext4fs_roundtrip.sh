#!/bin/bash
set -euo pipefail

if [ "$#" -ne 2 ]; then
    echo "Usage: $0 <host-make_ext4fs> <host-simg2img>" >&2
    exit 2
fi

make_ext4fs="$1"
simg2img="$2"
test_dir="$(mktemp -d)"
cleanup() {
    rm -f -- "$test_dir/source/file" "$test_dir/source/link" "$test_dir/fs_config" \
        "$test_dir/output.sparse" "$test_dir/output.img" "$test_dir/file.stat" \
        "$test_dir/link.stat" "$test_dir/root.stat" "$test_dir/file.contents"
    rmdir -- "$test_dir/source" "$test_dir" 2>/dev/null || true
}
trap cleanup EXIT

mkdir "$test_dir/source"
printf 'payload\n' > "$test_dir/source/file"
ln -s file "$test_dir/source/link"
printf '/ 123 456 0700\nfile 1000 1001 0640\nlink 1002 1003 0777\n' > "$test_dir/fs_config"

"$make_ext4fs" -s -l 16777216 -b 4096 -a / -C "$test_dir/fs_config" \
    "$test_dir/output.sparse" "$test_dir/source"
"$simg2img" "$test_dir/output.sparse" "$test_dir/output.img"
debugfs -R 'stat /file' "$test_dir/output.img" > "$test_dir/file.stat" 2>/dev/null
debugfs -R 'stat /link' "$test_dir/output.img" > "$test_dir/link.stat" 2>/dev/null
debugfs -R 'stat /' "$test_dir/output.img" > "$test_dir/root.stat" 2>/dev/null
debugfs -R 'cat /file' "$test_dir/output.img" > "$test_dir/file.contents" 2>/dev/null

grep -Eq 'Type: regular +Mode: +0640' "$test_dir/file.stat"
grep -Eq 'User: +1000 +Group: +1001' "$test_dir/file.stat"
grep -Eq 'Type: symlink +Mode: +0777' "$test_dir/link.stat"
grep -Eq 'User: +1002 +Group: +1003' "$test_dir/link.stat"
grep -Fq 'Fast link dest: "file"' "$test_dir/link.stat"
grep -Eq 'Type: directory +Mode: +0755' "$test_dir/root.stat"
grep -Eq 'User: +0 +Group: +0' "$test_dir/root.stat"
test "$(cat "$test_dir/file.contents")" = 'payload'
echo "Host EXT4 diagnostic round-trip checks passed; this does not validate Android or AVB."
