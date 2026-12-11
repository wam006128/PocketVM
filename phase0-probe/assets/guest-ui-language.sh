#!/system/bin/sh
# This file runs inside the pinned Android 15 guest. Only system UI packages
# receive a display language preference. Android's system locale is untouched.
while [ "$(getprop sys.boot_completed)" != 1 ]; do sleep 2; done
for pkg in com.android.settings com.android.launcher3 com.android.systemui; do
    locales=$(cmd locale get-app-locales "$pkg" --user 0)
    case "$locales" in
        *" [zh-CN]")
            # SystemUI starts before Android restores the per-app locale at boot.
            # Refresh its live resources using the equivalent Simplified Chinese tag.
            if [ "$pkg" = com.android.systemui ]; then
                cmd locale set-app-locales "$pkg" --user 0 --locales zh-Hans-CN
                cmd locale set-app-locales "$pkg" --user 0 --locales zh-CN
            fi
            ;;
        *" []") cmd locale set-app-locales "$pkg" --user 0 --locales zh-CN ;;
        *) echo "POCKETVM_UI_LOCALE $pkg preserved"; continue ;;
    esac
    cmd locale get-app-locales "$pkg" --user 0
done
