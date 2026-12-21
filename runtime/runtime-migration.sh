#!/system/bin/sh
# Remove only verified, obsolete launchers after the replacement has been installed.
# Keep modified scripts and all files outside the application's own runtime tree.
remove_previous_launchers() (
    previous=solbraid
    test -d "$1" && test ! -L "$1" || exit 1
    cd "$1" || exit 1
    for part in opt galiais-codex; do
        test ! -L "$part" && cd "$part" || exit 1
    done
    for file in "usr/lib/chatgpt/resources/$previous" "android/$previous-cli.mjs" "android/$previous-ctl-client.mjs"; do
        test -f "$file" && test ! -L "$file" || continue
        test "$(readlink -f "$file")" = "$(pwd -P)/$file" || continue
        digest=$(sha256sum < "$file") || exit 1
        case "$file:${digest%% *}" in
            "usr/lib/chatgpt/resources/$previous:5661a922c974a39c25426e1b2a217e9d90737c2c8d898a4e841a065cff1e5c4d"|\
            "android/$previous-cli.mjs:d17345a9be34a3d13da7d0763466eb6c6b55e67455ec89fb200da72d1da43f82"|\
            "android/$previous-cli.mjs:7bdac3a8568aaee84a928233cc9c5e220d5cd97229d6dca7ed7f22269230f26e"|\
            "android/$previous-ctl-client.mjs:7321eee8ebdf5ab09c4b09cee93d339e33d21a8f4393e2e289f5646f17f14405")
                rm -- "$file" ;;
        esac
    done
)
