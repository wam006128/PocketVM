#!/system/bin/sh
# PocketVM's pinned offline Vetro guest. Each command uses the ordinary Guest shell.
set -u
umask 077

request=${1:-}
action=${2:-}
case "$request" in
    ''|*[!a-zA-Z0-9_-]*) exit 2 ;;
esac
[ "${#request}" -le 48 ] || exit 2

value() {
    printf 'PVM_REGION_VALUE:%s:%s=%s\n' "$request" "$1" "$2"
}

finish() {
    if [ "$1" != FAIL ] && ! sync; then
        value detail flushFailed
        printf 'PVM_REGION_RESULT:%s:FAIL\n' "$request"
        exit 1
    fi
    value detail "$2"
    printf 'PVM_REGION_RESULT:%s:%s\n' "$request" "$1"
    [ "$1" != FAIL ]
    exit $?
}

case "$action" in
    read|restore|tokyo|paris|new_york) ;;
    *) finish FAIL invalidAction ;;
esac

[ "$(id -u)" = 2000 ] &&
    [ "$(getprop ro.product.device)" = vetro_arm64 ] &&
    [ "$(getprop ro.build.id)" = BP1A.250505.005.D1 ] &&
    [ "$(getprop ro.build.version.sdk)" = 35 ] &&
    [ "$(getprop sys.boot_completed)" = 1 ] &&
    [ "$(am get-current-user 2>/dev/null)" = 0 ] ||
    finish FAIL unsupportedGuest

state=/data/local/tmp/pocketvm-region-state
if [ ! -d "$state" ]; then
    mkdir -m 700 "$state" 2>/dev/null || finish FAIL stateDirectoryUnavailable
fi
[ ! -L "$state" ] && [ "$(stat -c '%u:%a' "$state" 2>/dev/null)" = 2000:700 ] ||
    finish FAIL invalidStateDirectory
exec 9>"$state/lock" || finish FAIL stateLockUnavailable
flock -xn 9 9>&9 || finish FAIL guestRegionBusy

saved_app_op="$state/mock-app-op"
restore_app_op() {
    [ -f "$saved_app_op" ] || return 0
    read -r saved_mode <"$saved_app_op" || return 1
    case "$saved_mode" in
        allow|ignore|deny|default|foreground) ;;
        *) return 1 ;;
    esac
    cmd appops set com.android.shell android:mock_location "$saved_mode" >/dev/null 2>&1 &&
        rm -- "$saved_app_op"
}

restore_app_op || finish FAIL mockPermissionRestoreFailed

provider=pocketvm_region_test
helper_package=dev.pocketvm.regionprobe
helper_receiver="$helper_package/.GuestRegionReceiver"
helper="$(dirname -- "$0")/guest-region-helper.apk"
[ -f "$helper" ] && [ ! -L "$helper" ] &&
    [ "$(stat -c '%u:%a' "$helper" 2>/dev/null)" = 2000:400 ] ||
    finish FAIL helperPayloadMissing

helper_size=$(stat -c '%s' "$helper" 2>/dev/null) || finish FAIL helperPayloadUnreadable
[ "$helper_size" -gt 0 ] && [ "$helper_size" -le 131072 ] || finish FAIL helperPayloadSize
first_install=0
if ! pm path --user 0 "$helper_package" >/dev/null 2>&1; then
    pm install -R --user 0 --pkg "$helper_package" -S "$helper_size" <"$helper" >/dev/null 2>&1 ||
        finish FAIL helperInstallFailed
    first_install=1
fi
installed=$(pm path --user 0 "$helper_package" 2>/dev/null | sed -n 's/^package://p')
if ! cmp -s -- "$helper" "$installed"; then
    # Only replace the known diagnostic shipped in 0.3 and 0.3.2. Android also
    # enforces signer continuity. Never uninstall an unknown namesake.
    old_hash=$(sha256sum "$installed" 2>/dev/null | cut -d ' ' -f1)
    [ "$old_hash" = 76328a0493e704e145f529c8f1d9bb83e2df348551e7626e97e450cf0f9712f2 ] ||
        finish FAIL incompatibleHelperInstalled
    pm install -r --user 0 --pkg "$helper_package" -S "$helper_size" <"$helper" >/dev/null 2>&1 ||
        finish FAIL helperUpgradeFailed
    installed=$(pm path --user 0 "$helper_package" 2>/dev/null | sed -n 's/^package://p')
fi
cmp -s -- "$helper" "$installed" || finish FAIL incompatibleHelperInstalled
if [ "$first_install" = 1 ]; then
    # Never use install -g here. On this image it also grants CHANGE_CONFIGURATION.
    for grant in ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION ACCESS_BACKGROUND_LOCATION; do
        pm grant --user 0 "$helper_package" "android.permission.$grant" >/dev/null 2>&1 ||
            finish FAIL helperLocationGrantFailed
    done
fi

config_permission=android.permission.CHANGE_CONFIGURATION
config_marker="$state/temporary-locale-access"
config_is_default() {
    config_op=$(cmd appops get --user 0 "$helper_package" android:write_settings 2>/dev/null) || return 1
    printf '%s\n' "$config_op" | grep -Eq '^(Default mode: default$|WRITE_SETTINGS: default(;|$))' || return 1
    grants=$(dumpsys package "$helper_package" 2>/dev/null | grep -F "$config_permission") || return 1
    case "$grants" in *"granted=true"*) return 1 ;; esac
}

release_config() {
    [ -f "$config_marker" ] || return 0
    cmd appops set --user 0 "$helper_package" android:write_settings default >/dev/null 2>&1 || return 1
    pm revoke --user 0 "$helper_package" "$config_permission" >/dev/null 2>&1 || return 1
    config_is_default && rm -- "$config_marker"
}

release_config || finish FAIL localeAccessRestoreFailed
trap 'release_config >/dev/null 2>&1' EXIT

valid_tags() {
    [ "${#1}" -le 350 ] && printf '%s\n' "$1" |
        grep -Eq '^[a-zA-Z]{2,3}(-[a-zA-Z0-9]{1,8})*(,[a-zA-Z]{2,3}(-[a-zA-Z0-9]{1,8})*)*$'
}

write_locales() {
    valid_tags "$1" && config_is_default || return 1
    # Journal before granting either permission, then immediately revoke both.
    # The guest receiver is protected by DUMP and accepts only language tags.
    printf 'pending\n' >"$config_marker" && sync || return 1
    accepted=1
    if pm grant --user 0 "$helper_package" "$config_permission" >/dev/null 2>&1 &&
        cmd appops set --user 0 "$helper_package" android:write_settings allow >/dev/null 2>&1 &&
        am broadcast --receiver-foreground --include-stopped-packages --user 0 \
            -n "$helper_receiver" -a "$helper_package.SET_LOCALES" --es tags "$1" 2>/dev/null |
            grep -Fq 'result=-1, data="PVM_LANG_REQUESTED"'; then
        accepted=0
    fi
    release_config || finish FAIL localeAccessRestoreFailed
    return "$accepted"
}

profile_locale() {
    case "$1" in
        tokyo) echo ja-JP ;;
        paris) echo fr-FR ;;
        new_york) echo en-US ;;
    esac
}

profile_zone() {
    case "$1" in
        tokyo) echo Asia/Tokyo ;;
        paris) echo Europe/Paris ;;
        new_york) echo America/New_York ;;
    esac
}

profile_coordinates() {
    case "$1" in
        tokyo) echo 35.6762,139.6503 ;;
        paris) echo 48.8566,2.3522 ;;
        new_york) echo 40.7128,-74.0060 ;;
    esac
}

from_result() {
    printf '%s\n' "$readings" | cut -d '|' -f "$1"
}

collect() {
    response=$(am broadcast --receiver-foreground --include-stopped-packages --user 0 \
        -n "$helper_receiver" -a "$helper_package.REGION_READ" --es profile "$1" 2>/dev/null) || return 1
    readings=$(printf '%s\n' "$response" |
        sed -n 's/^Broadcast completed: result=-1, data="PVM_REGION_HELPER:\([^"]*\)".*/\1/p')
    [ -n "$readings" ] || return 1
    actual_tags=$(from_result 1)
    valid_tags "$actual_tags" || return 1
    actual_locale=${actual_tags%%,*}
    actual_zone=$(from_result 2)
    actual_time=$(from_result 3)
    actual_mock=$(from_result 4)
    latitude=$(from_result 5)
    longitude=$(from_result 6)
    format_locale=$(from_result 7)
    number_sample=$(from_result 8)
    currency_sample=$(from_result 9)
    date_sample=$(from_result 10)
    app_locale=$(from_result 11)
    formats_match=$(from_result 12)
    valid_tags "$format_locale" && valid_tags "$app_locale" || return 1
    for sample in "$number_sample" "$currency_sample" "$date_sample"; do
        [ -n "$sample" ] && [ "${#sample}" -le 256 ] || return 1
        case "$sample" in *[!a-zA-Z0-9+/=]*) return 1 ;; esac
    done
    case "$actual_zone" in
        ''|*[!a-zA-Z0-9_/+-]*) return 1 ;;
    esac
    case "$actual_time" in
        ''|*[!0-9:+TZ-]*) return 1 ;;
    esac
    case "$actual_mock" in
        true) [ "$latitude,$longitude" = "$(profile_coordinates "$1")" ] || return 1 ;;
        false|unknown) ;;
        *) return 1 ;;
    esac
}

report() {
    value profile "$1"
    value locale "$actual_locale"
    value appLocale "$app_locale"
    value formatLocale "$format_locale"
    value number "$number_sample"
    value currency "$currency_sample"
    value dateTime "$date_sample"
    value formatsMatch "$formats_match"
    value timeZone "$actual_zone"
    value localTime "$actual_time"
    value mockLocation "$actual_mock"
    if [ "$actual_mock" = true ]; then
        value latitude "$latitude"
        value longitude "$longitude"
    fi
}

write_mock() {
    ops=$(cmd appops get com.android.shell android:mock_location 2>/dev/null) || return 1
    mode=$(printf '%s\n' "$ops" | sed -n 's/^MOCK_LOCATION: \([a-z]*\).*$/\1/p')
    # Android 15 can print both "No operations." and "Default mode: deny".
    if [ -z "$mode" ] && printf '%s\n' "$ops" | grep -Fxq 'No operations.'; then
        mode=$(printf '%s\n' "$ops" | sed -n 's/^Default mode: \([a-z]*\).*$/\1/p')
        mode=${mode:-default}
    fi
    case "$mode" in
        allow|ignore|deny|default|foreground) ;;
        *) return 1 ;;
    esac
    printf '%s\n' "$mode" >"$state/mock-app-op.new" &&
        mv "$state/mock-app-op.new" "$saved_app_op" && sync || return 1
    if ! cmd appops set com.android.shell android:mock_location allow >/dev/null 2>&1; then
        restore_app_op
        return 1
    fi
    written=1
    if [ "$1" = none ]; then
        cmd location providers remove-test-provider "$provider" >/dev/null 2>&1 && written=0
    else
        cmd location providers add-test-provider "$provider" >/dev/null 2>&1 &&
            cmd location providers set-test-provider-enabled "$provider" true >/dev/null 2>&1 &&
            cmd location providers set-test-provider-location "$provider" \
                --location "$(profile_coordinates "$1")" >/dev/null 2>&1 && written=0
    fi
    restore_app_op || return 1
    if [ "$written" -ne 0 ] && [ "$1" = none ]; then
        collect none && [ "$actual_mock" = false ]
        return $?
    fi
    return "$written"
}

formats_ok() {
    [ "$actual_locale" = "$format_locale" ] && [ "$app_locale" = "$actual_locale" ] &&
        [ "$formats_match" = true ]
}

switch_to() {
    cmd alarm set-timezone "$2" >/dev/null 2>&1 || return 1
    if [ "$actual_tags" != "$3" ] || [ "${4:-}" = rollback ]; then
        # A request may have succeeded even if its reply was lost. Re-read on rollback.
        if [ "${4:-}" = rollback ]; then
            collect none || return 1
        fi
        [ "$actual_tags" = "$3" ] || write_locales "$3" || return 1
    fi
    write_mock "$1" || return 1
    attempt=0
    until collect "$1" && [ "$actual_zone" = "$2" ] && [ "$actual_tags" = "$3" ] && formats_ok; do
        attempt=$((attempt + 1))
        [ "$attempt" -lt 4 ] || return 1
        sleep 1
    done
    if [ "$1" = none ]; then
        [ "$actual_mock" = false ]
    else
        [ "$actual_mock" = true ]
    fi
}

show_profile() {
    report "$1"
    formats_ok || finish PARTIAL formatMismatch
    if [ "$1" = none ]; then
        [ "$actual_mock" = false ] || finish PARTIAL locationUnverified
        finish OK "$2"
    fi
    [ "$actual_zone" = "$(profile_zone "$1")" ] || finish PARTIAL timeZoneDiffers
    [ "$actual_mock" = true ] || finish PARTIAL locationUnverified
    [ "$actual_locale" = "$(profile_locale "$1")" ] || finish PARTIAL localeNeedsGuestSettings
    finish OK "$2"
}

current=none
if [ -f "$state/current" ]; then
    read -r current <"$state/current" || finish FAIL unreadableProfile
fi
case "$current" in
    none|tokyo|paris|new_york) ;;
    *) finish FAIL invalidProfileRecord ;;
esac
if ! collect "$current"; then
    value profile "$current"
    value mockLocation unknown
    finish FAIL helperUnavailable
fi

[ "$action" != read ] || show_profile "$current" read
if [ "$action" = "$current" ] &&
    [ "$actual_zone" = "$(profile_zone "$current")" ] &&
    [ "$actual_tags" = "$(profile_locale "$current")" ] && formats_ok &&
    [ "$actual_mock" = true ]; then
    show_profile "$current" alreadyApplied
fi

baseline="$state/original"
previous_zone="$actual_zone"
previous_tags="$actual_tags"
previous_provider=none
if [ "$actual_mock" = true ]; then
    previous_provider="$current"
fi
if [ ! -f "$baseline" ]; then
    [ "$current" = none ] && [ "$actual_mock" = false ] || finish FAIL unknownInitialState
    [ "$action" != restore ] || show_profile none noChanges
    printf '%s %s\n' "$actual_zone" "$actual_tags" >"$state/original.new" &&
        mv "$state/original.new" "$baseline" && sync || finish FAIL baselineNotSaved
fi
read -r original_zone original_locale <"$baseline" || finish FAIL invalidBaseline
case "$original_zone" in
    ''|*[!a-zA-Z0-9_/+-]*) finish FAIL invalidBaseline ;;
esac
valid_tags "$original_locale" || finish FAIL invalidBaseline

if [ "$action" = restore ]; then
    next=none
    next_zone="$original_zone"
    next_tags="$original_locale"
else
    next="$action"
    next_zone=$(profile_zone "$next")
    next_tags=$(profile_locale "$next")
    [ "$(cmd location is-location-enabled 2>/dev/null)" = true ] ||
        finish FAIL guestLocationDisabled
fi

if switch_to "$next" "$next_zone" "$next_tags" &&
    printf '%s\n' "$next" >"$state/current.new" &&
    mv "$state/current.new" "$state/current"; then
    if [ "$next" = none ]; then
        rm -- "$baseline" || finish FAIL baselineNotCleared
    fi
    show_profile "$next" applied
fi

if restore_app_op && switch_to "$previous_provider" "$previous_zone" "$previous_tags" rollback; then
    sync || finish FAIL rollbackUnverified
    report "$current"
    finish FAIL previousProfileRestored
fi
finish FAIL rollbackUnverified
