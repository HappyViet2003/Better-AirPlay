#!/usr/bin/env bash
# Legt einmalig den Schlüssel an, mit dem alle Releases signiert werden, und hinterlegt ihn als GitHub-Secrets.
#
#   scripts/setup-signing.sh                Schlüssel erzeugen und Secrets setzen
#   scripts/setup-signing.sh --upload-only  Secrets aus dem vorhandenen Schlüssel neu setzen
set -euo pipefail

REPO="HappyViet2003/Better-AirPlay"
DIR="$HOME/.better-airplay"
KEYSTORE="$DIR/release.jks"
PROPERTIES="$DIR/release.properties"
ALIAS="better-airplay"

fail() {
  echo "Fehler: $*" >&2
  exit 1
}

upload_only=false
case "${1:-}" in
  "") ;;
  --upload-only) upload_only=true ;;
  -h | --help)
    sed -n '2,5s/^# \{0,1\}//p' "$0"
    exit 0
    ;;
  *) fail "Unbekannte Option $1. Erlaubt ist nur --upload-only." ;;
esac

# Unter macOS gibt es /usr/bin/keytool auch ohne Java, deshalb wird es wirklich aufgerufen.
KEYTOOL="keytool"
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/keytool" ]; then KEYTOOL="$JAVA_HOME/bin/keytool"; fi
"$KEYTOOL" -help >/dev/null 2>&1 || fail "keytool fehlt. Bitte ein JDK (17 oder neuer) installieren."

command -v gh >/dev/null 2>&1 || fail "Die GitHub CLI fehlt. Installieren: https://cli.github.com"
gh auth status --hostname github.com >/dev/null 2>&1 || fail "Nicht bei GitHub angemeldet. Bitte zuerst: gh auth login"
secrets=$(gh secret list --repo "$REPO" 2>/dev/null) || fail "Kein Zugriff auf die Secrets von $REPO. Stimmt das angemeldete Konto?"

umask 077
if [ "$upload_only" = true ]; then
  [ -f "$KEYSTORE" ] && [ -f "$PROPERTIES" ] || fail "In $DIR fehlt release.jks oder release.properties. Bitte aus der Sicherung zurückholen."
else
  if [ -e "$KEYSTORE" ] || [ -e "$PROPERTIES" ]; then
    fail "In $DIR liegt schon ein Schlüssel. Er wird nie überschrieben, sonst wären keine Updates mehr möglich.
        Nur die Secrets neu setzen: $0 --upload-only"
  fi
  # Ein neuer Schlüssel auf einem zweiten Rechner würde installierte Apps von allen Updates abschneiden.
  if grep -q '^KEYSTORE_BASE64' <<<"$secrets"; then
    fail "In $REPO ist schon ein Schlüssel hinterlegt, hier fehlt aber $DIR.
        Bitte den Ordner aus der Sicherung zurückholen. Nur wenn er endgültig verloren ist, von vorn beginnen mit:
        gh secret delete KEYSTORE_BASE64 --repo $REPO"
  fi
  mkdir -p "$DIR"
  chmod 700 "$DIR"

  # Erst fertig erzeugen, dann an den endgültigen Platz: Ein Abbruch hinterlässt keinen halben Schlüssel.
  work=$(mktemp -d "$DIR/neu.XXXXXX")
  trap 'rm -rf "$work"' EXIT
  password=$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')
  [ "${#password}" -eq 64 ] || fail "Es ließ sich kein zufälliges Passwort erzeugen."

  echo "Erzeuge den Schlüssel ..."
  # PKCS12 kennt nur ein Passwort für Datei und Schlüssel.
  STOREPASS="$password" "$KEYTOOL" -genkeypair -keystore "$work/release.jks" -storetype PKCS12 -storepass:env STOREPASS \
    -alias "$ALIAS" -keyalg RSA -keysize 4096 -validity 10957 -dname "CN=Better-AirPlay"
  printf 'storeFile=release.jks\nstorePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' \
    "$password" "$ALIAS" "$password" >"$work/release.properties"
  chmod 600 "$work/release.jks" "$work/release.properties"
  mv "$work/release.properties" "$PROPERTIES"
  mv "$work/release.jks" "$KEYSTORE"
fi

property() { sed -n "s/^$1=//p" "$PROPERTIES"; }

password=$(property storePassword)
key_alias=$(property keyAlias)
STOREPASS="$password" "$KEYTOOL" -list -keystore "$KEYSTORE" -storepass:env STOREPASS -alias "$key_alias" >/dev/null 2>&1 ||
  fail "$PROPERTIES passt nicht zu $KEYSTORE."

# Die Werte gehen nur über stdin an gh, so stehen sie nie in der Prozessliste.
set_secret() { gh secret set "$1" --repo "$REPO" >/dev/null || fail "Das Secret $1 ließ sich nicht setzen. Der Schlüssel ist sicher gespeichert, erneut versuchen mit: $0 --upload-only"; }

echo "Setze die Secrets in $REPO ..."
base64 <"$KEYSTORE" | tr -d '\n' | set_secret KEYSTORE_BASE64
printf '%s' "$password" | set_secret KEYSTORE_PASSWORD
printf '%s' "$key_alias" | set_secret KEY_ALIAS
property keyPassword | tr -d '\n' | set_secret KEY_PASSWORD

cat <<TEXT

Fertig. Product CI kann jetzt signierte Releases bauen.

WICHTIG: Sichere jetzt den ganzen Ordner
    $DIR
an einem zweiten, sicheren Ort (z. B. Passwortmanager oder verschlüsselter USB-Stick).

Geht der Schlüssel verloren, gibt es nie wieder Updates für installierte Apps: Android nimmt nur
Updates mit derselben Signatur an. GitHub gibt die Secrets nicht wieder heraus, sie sind keine Sicherung.
Der Ordner gehört nie ins Repository und darf an niemanden weitergegeben werden.
TEXT
