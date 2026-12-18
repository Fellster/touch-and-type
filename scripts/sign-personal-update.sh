#!/usr/bin/env bash
# Run on the original signing machine. Passwords are prompted by the tools.
set -euo pipefail
umask 077
die() { echo "$*" >&2; exit 1; }
[[ $# == 5 ]] || die "Usage: $0 original-v1.13.apk unsigned.apk original.keystore alias output.apk"
original=$1
candidate=$2
store=$3
alias_name=$4
output=$5
[[ -f $original && -f $candidate && -f $store ]] || die "Missing APK or original keystore."
[[ ! -e $output && ! -L $output ]] || die "Refusing to overwrite output."
work=$(mktemp -d "$(dirname "$output")/.noted-sign.XXXXXXXX")
trap 'rm -rf -- "$work"' EXIT

check_package() {
    local info permissions
    info=$(aapt dump badging "$1") || return 1
    [[ $info == "package: name='com.keithfell.noted.personal' versionCode='$2' versionName='$3' "* ]] ||
        die "Unexpected application ID or version for $1"
    permissions=$(aapt dump permissions "$1") || return 1
    [[ $permissions != *android.permission.INTERNET* ]] || die "Unexpected INTERNET permission."
}

certificate() {
    local report fingerprint
    report=$(apksigner verify --print-certs "$1") || return 1
    fingerprint=$(sed -nE 's/^Signer #[0-9]+ certificate SHA-256 digest: ([0-9a-f]+)$/\1/p' <<<"$report")
    [[ $fingerprint =~ ^[0-9a-f]{64}$ ]] || die "Expected exactly one signing certificate."
    printf '%s\n' "$fingerprint"
}

check_package "$original" 14 1.13-test
expected=$(certificate "$original")
# Both cloud test APKs were signed with this disposable certificate.
[[ $expected != 0de52c804b0fabaaa8d1952d061d02b1d7648f9161893065387fe89d974fc996 ]] ||
    die "Cloud test APK rejected. Supply the original Pixel installation APK."
check_package "$candidate" 15 1.13.1
zipalign -c -P 16 4 "$candidate"
keytool -exportcert -keystore "$store" -alias "$alias_name" -file "$work/cert.der"
digest=$(openssl dgst -sha256 -r "$work/cert.der")
[[ ${digest%% *} == "$expected" ]] || die "Signing certificate mismatch. Stopped before signing."
apksigner sign --ks "$store" --ks-key-alias "$alias_name" --out "$work/update.apk" "$candidate"
actual=$(certificate "$work/update.apk")
[[ $actual == "$expected" ]] || die "Final signing certificate mismatch."
check_package "$work/update.apk" 15 1.13.1
ln "$work/update.apk" "$output"
echo "Verified matching SHA-256 signing certificate: $actual"
