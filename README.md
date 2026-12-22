<p align="center">
  <img src="docs/logo.svg" alt="Better-AirPlay" width="480">
</p>

# Better-AirPlay

[![CI](../../actions/workflows/ci.yml/badge.svg)](../../actions/workflows/ci.yml)

Eine App für den Fire TV, die ihn zum AirPlay-Empfänger macht: Der Mac spiegelt seinen Bildschirm samt Ton über das WLAN auf den Fernseher. Kein Apple TV, kein Konto, keine Werbung.

Der Schwerpunkt liegt auf einem flüssigen Bild (bis 1080p mit 60 Bildern pro Sekunde) und einem Ton, der dazu passt.

## Stand der Prüfung

Stand 22.12.2026, von Hand geprüft mit dem [Simulator](#entwicklung) in zwei Emulatoren (Android 14 TV und Android 11). **Auf einem echten Fire TV und mit einem echten Mac ist noch nichts gemessen**, dafür gibt es die [Checkliste](#checkliste-für-das-echte-gerät).

| Geprüft | Ergebnis |
|---|---|
| 1080p mit 60 fps bei schwankendem WLAN | über 99 % der Bilder exakt im Takt eingeplant |
| 30 Minuten am Stück (Release-Version, Android 14) | 108.000 Bilder ohne Verlust, im Schnitt 60 fps, 0,2 % verspätet übersprungen, Speicher stabil |
| Ton (AAC-ELD) | ohne Aussetzer, auch bei 10 % verlorenen Paketen. Versatz zum Bild laut App unter 5 ms (Android 11), ohne echtes Audiogerät bis 50 ms |
| Verzögerung im Empfänger | rund 40 ms mit Puffer *Direkt*, 80 bis 145 ms mit *Ausgewogen* |
| Verbinden, Trennen, Abbruch, sofort neu verbinden, Auflösungswechsel, Home-Taste, Pause | bestanden |
| Code vom Fernseher richtig und falsch, Autostart, nach vorne holen | bestanden |
| Update in der App: neu, falsche Prüfsumme, falsche Signatur, Server weg, überspringen | bestanden |

## Was es kann und was nicht

| Geht | Geht nicht |
|---|---|
| Bildschirm eines Macs spiegeln, mit Ton | Netflix, Apple TV+ und andere Inhalte mit Kopierschutz (DRM): Der Mac liefert dafür kein Bild |
| 720p, 1080p oder 1440p, je nach Einstellung | 4K und HEVC (nicht in dieser Version) |
| Koppeln mit Code vom Fernseher | mehrere Macs gleichzeitig |
| Updates direkt in der App | Geräte mit Vega OS |
| Betrieb im eigenen Netz, ohne Server im Internet | Mac und Fire TV in verschiedenen Netzen |

**Vega OS:** Neuere Sticks laufen nicht mehr mit Android und können diese App nicht installieren. Laut [AFTVnews](https://www.aftvnews.com/these-are-the-fire-tvs-that-dont-support-sideloading-or-downloader-due-to-vega-os/) sind das der Fire TV Stick 4K Select (2025), der Fire TV Stick HD (2026) und der Fire TV Stick 4K der 3. Generation (2026). Nachsehen unter *Einstellungen → Mein Fire TV → Info*: Dort muss „Fire OS“ stehen, mindestens Version 6.

## Installation auf dem Fire TV

**Vorbereiten**

1. *Einstellungen → Mein Fire TV* öffnen (bei Fernsehern mit eingebautem Fire TV: *Gerät und Software*).
2. Fehlt dort der Punkt *Entwickleroptionen*: *Info* öffnen und den obersten Eintrag mit dem Gerätenamen siebenmal anklicken.

**Weg 1: mit der App Downloader**

1. *Downloader* aus dem Amazon Appstore installieren.
2. *Entwickleroptionen → Unbekannte Apps installieren → Downloader* einschalten. Unter Fire OS 6 heißt der Schalter *Apps unbekannter Herkunft* und gilt für alle Apps.
3. In Downloader diese Adresse eingeben und die Installation bestätigen:

   ```
   github.com/HappyViet2003/Better-AirPlay/releases/latest/download/Better-AirPlay.apk
   ```

**Weg 2: mit adb vom Mac**

1. *Entwickleroptionen → ADB-Debugging* einschalten. Die IP-Adresse steht unter *Info → Netzwerk*.
2. Das APK vom [neuesten Release](https://github.com/HappyViet2003/Better-AirPlay/releases/latest) laden und installieren:

   ```bash
   adb connect <IP-des-Fire-TV>:5555
   adb install -r Better-AirPlay.apk
   ```

Wer prüfen möchte, ob der Download vollständig ist, lädt `Better-AirPlay.apk.sha256` daneben und ruft `shasum -a 256 -c Better-AirPlay.apk.sha256` auf.

## Bedienung

1. **Better AirPlay** auf dem Fire TV öffnen.
2. Am Mac im **Kontrollzentrum** auf **Bildschirmsynchronisierung** klicken und den Fernseher auswählen.
3. Fragt der Mac nach einem Code, die vier Ziffern vom Fernseher eintippen.
4. Beenden: am Mac denselben Eintrag noch einmal anklicken oder auf der Fernbedienung OK drücken und **Trennen** wählen.

Dieselben Schritte stehen auf der Startseite der App, Lösungen für die häufigsten Probleme unter **Hilfe**.

Ob der Mac den Schreibtisch synchronisiert oder erweitert, stellst du in macOS unter *Systemeinstellungen → Displays* ein.

### Einstellungen

| Einstellung | Bedeutung |
|---|---|
| Name | So erscheint der Fernseher am Mac. |
| Automatisch starten | Der Empfänger ist nach dem Einschalten bereit, ohne dass du die App öffnest. |
| Nach vorne holen | Das Bild erscheint von selbst, auch wenn eine andere App offen ist, siehe [unten](#nach-vorne-holen). |
| Code verlangen | Neue Macs müssen einmal den Code vom Fernseher eingeben. Sinnvoll, wenn andere im selben Netz sind. |
| Puffer | Gleicht Schwankungen im WLAN aus und verzögert dafür Bild und Ton gemeinsam. **Direkt**: kein zusätzlicher Puffer, für Maus und Tastatur. **Ausgewogen**: ab 50 ms, die Vorgabe. **Flüssig**: ab 120 ms, für Videos und schwaches WLAN. Schwankt das WLAN stärker, wächst der Puffer von selbst (außer bei *Direkt*). |
| Auflösung | 720p, 1080p (Vorgabe) oder 1440p. Kleiner braucht weniger WLAN und weniger Rechenleistung. |
| Bildrate | 60 (Vorgabe) oder 30 Bilder pro Sekunde. |
| Ton am Fernseher | Ausgeschaltet läuft nur das Bild. |
| Statistik | Blendet Messwerte über dem Bild ein, siehe [Es ruckelt](#es-ruckelt). |

Änderungen gelten ab der nächsten Verbindung. Während der Übertragung blendet OK oder die Zurück-Taste eine Leiste zum Trennen und für die Statistik ein, nach zehn Sekunden verschwindet sie wieder. Solange ein Code zu sehen ist, bricht die Zurück-Taste die Kopplung ab.

### Nach vorne holen

Ist beim Verbinden gerade eine andere App offen, darf Better AirPlay sich nur mit einer besonderen Berechtigung davor schieben. Dafür gibt es auf dem Fire TV keinen Schalter, sie lässt sich einmalig per adb geben:

```bash
adb shell appops set io.github.happyviet2003.betterairplay SYSTEM_ALERT_WINDOW allow
```

Ohne diese Berechtigung öffnest du die App vor dem Verbinden selbst.

## Updates

Die App sucht auf GitHub nach neuen Versionen und bietet sie mit den Notizen des Releases an, nie während einer Übertragung. Sie lädt das neue APK, prüft Prüfsumme und Signatur und übergibt es dann an Fire OS, das vor der Installation noch einmal fragt.

Beim ersten Mal braucht Better AirPlay dafür selbst die Erlaubnis unter *Entwickleroptionen → Unbekannte Apps installieren*.

**Bekannte Grenze von Fire OS:** Nach einem fehlerhaften System-Update zeigen manche Geräte mit Fire OS 7 und 8 diese Liste unvollständig, dann fehlt Better AirPlay darin. Amazon verteilt seit September 2026 eine [Korrektur](https://www.aftvnews.com/amazon-has-fixed-the-fire-tv-bug-that-broke-sideloading-through-downloader-and-other-apps/) über *Info → Nach Updates suchen*. Bis dahin hilft einer dieser Wege:

- *ADB-Debugging* aus- und wieder einschalten und die Liste neu öffnen (hilft nicht immer).
- Die Erlaubnis per adb geben, der übliche Weg unter Android:
  `adb shell appops set io.github.happyviet2003.betterairplay REQUEST_INSTALL_PACKAGES allow`
- Das neue APK von Hand installieren wie beim ersten Mal. Die Einstellungen bleiben erhalten.

**Symbol nach einem Update weg:** Die App ist dann noch installiert, zu finden unter *Einstellungen → Anwendungen → Installierte Anwendungen verwalten*. Bis 0.1.3 lag das Symbol in einer Form in der APK, mit der manche Fire TVs nicht zurechtkommen, danach als PNG. Fire OS merkt sich fehlende Symbole: Bleibt die Kachel nach dem Update leer, den Fire TV neu starten. Hilft das nicht, die App einmal deinstallieren und neu installieren, dabei gehen die Einstellungen verloren.

## Wenn etwas nicht klappt

**Bekannte Grenze:** 1440p zeigt der Fire TV nur, wenn sein Decoder das schafft.

### Der Fernseher erscheint nicht am Mac

- **Gleiches Netz?** Mac und Fire TV müssen im selben Netz sein. Ein VPN auf einem der beiden Geräte kann stören.
- **Gäste-WLAN oder Client-Isolation?** Beides trennt die Geräte voneinander. Im Router abschalten oder ins normale WLAN wechseln.
- **mDNS blockiert?** Manche Router und Mesh-Systeme filtern Multicast. Auf dem Mac zeigt `dns-sd -B _airplay._tcp`, welche Empfänger ankommen (beenden mit `Ctrl+C`).
- **App offen?** Better AirPlay auf dem Fire TV einmal öffnen.

### Die Verbindung bricht ab oder kommt nicht zustande

- **macOS-Firewall:** Unter *Systemeinstellungen → Netzwerk → Firewall → Optionen* sollte „Alle eingehenden Verbindungen blockieren“ aus sein. Der Fernseher schickt dem Mac laufend Anfragen zum Uhrenabgleich, und ohne sie bricht der Mac ab.
- **Code gesperrt:** Nach zehn falschen Eingaben nimmt die App keinen Code mehr an, bis der Fernseher neu startet. Die Startseite weist darauf hin.

### Es ruckelt

1. **Netz:** 5 GHz statt 2,4 GHz verwenden, am besten den Fire TV per LAN-Adapter anschließen. Hängt nur eines der beiden Geräte am WLAN, halbiert das die Last.
2. **Puffer** auf *Flüssig* stellen.
3. **Auflösung** auf 720p stellen.
4. **Statistik** einschalten und nachsehen, wo es klemmt:

| Was die Statistik zeigt | Was es bedeutet |
|---|---|
| *Bildschirm* steht nicht auf 60 Hz | Der Fernseher zeigt nicht jedes Bild gleich lang. Auf dem Fire TV unter *Einstellungen → Töne und Bildschirm → Display* 1080p oder 4K mit 60 Hz wählen. |
| Es kommen deutlich weniger als 60 Bilder pro Sekunde an, obwohl sich viel bewegt | Der Mac sendet nicht mehr oder das WLAN bremst. Bei stillem Bild ist das normal: Der Mac sendet dann kaum etwas. |
| Übersprungene Bilder steigen | Bilder kommen zu spät an. Größeren Puffer wählen oder das Netz verbessern. |
| Verworfene Bilder steigen, die Warteschlange des Decoders wächst | Der Fire TV kommt nicht hinterher. Kleinere Auflösung wählen. |
| Verlorene Tonpakete steigen | Das WLAN verliert Pakete. |
| Versatz zwischen Ton und Bild | Positiv: Der Ton kommt zu spät. |

Ein Protokoll für Fehlerberichte liefert `adb logcat -s BetterAirPlay`.

## Checkliste für das echte Gerät

- [ ] App installiert und gestartet, der Fernseher erscheint am Mac
- [ ] Verbinden, trennen und sofort neu verbinden
- [ ] Video im Vollbild: flüssig, Ton und Bild passen zusammen
- [ ] Tippen und dann nichts tun: Der letzte Buchstabe erscheint sofort und nicht erst bei der nächsten Änderung
- [ ] Maus und Fenster bewegen mit Puffer *Direkt* und *Flüssig* verglichen
- [ ] Lautstärke am Mac ändert die Lautstärke am Fernseher
- [ ] Code: richtig, falsch, bekannter Mac verbindet ohne Code
- [ ] 720p, 1080p und 1440p
- [ ] 30 Minuten am Stück, auch mit stehendem Bild
- [ ] WLAN aus und wieder an: Der Fernseher erscheint von selbst wieder
- [ ] Home-Taste während der Übertragung und wieder zurück
- [ ] Verbinden, während eine andere App offen ist (mit der Berechtigung von oben)
- [ ] Fire TV neu gestartet: Der Empfänger ist ohne Öffnen der App bereit
- [ ] Update auf ein neueres Release aus der App heraus, danach ist das Symbol auf der Startseite noch da

## Entwicklung

| Modul | Inhalt |
|---|---|
| `core` | AirPlay-Protokoll und Ablauf der Updates, reines Kotlin ohne Android |
| `app` | Android-App: Oberfläche, Dienst, Bild und Ton über MediaCodec, nativer Code für FairPlay und ALAC |
| `simulator` | simulierter Mac: baut eine echte AirPlay-Sitzung auf und sendet Bild und Ton |

Nötig sind JDK 21 und das Android SDK mit `platforms;android-35`, `build-tools;35.0.0`, `ndk;28.2.13676358` und `cmake;3.22.1`.

```bash
./gradlew :app:assembleDebug        # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:installDebug         # auf das per adb verbundene Gerät
./gradlew :core:build :simulator:build :app:assembleDebug :app:assembleRelease :app:lintDebug   # alles wie in der CI
```

Der Simulator ersetzt den Mac, auch gegen eine App im Emulator:

```bash
./gradlew :simulator:installDist
simulator/build/install/simulator/bin/simulator selftest    # 13 Szenarien gegen den Empfänger aus core, rund 20 Sekunden
simulator/build/install/simulator/bin/simulator --help      # einzelne Sitzung gegen ein Gerät
```

Einen Emulator erreicht der Simulator über Weiterleitungen in der Emulator-Konsole (`telnet localhost 5554`, danach `auth <Token>`): `redir add tcp:17000:7000`, ebenso tcp 17001 und 17002 sowie udp 17003 bis 17005 auf 7001 bis 7005. Dann `simulator --port 17000 --port-offset 10000`. Während einer Übertragung schreibt die App jede Sekunde eine Zeile `STATS …` ins Protokoll (`adb logcat -s BetterAirPlay`).

Die Version steht nirgends im Code, sie kommt beim Bauen aus dem letzten Tag `vX.Y.Z`: genau auf `v0.1.0` heißt der Build `0.1.0`, drei Commits später `0.1.1-alpha.3`. `-PappVersion=0.2.0` setzt eine feste Nummer.

### Neue Version veröffentlichen

**Einmalig vorher:** `scripts/setup-signing.sh` erzeugt den Schlüssel in `~/.better-airplay` und hinterlegt ihn als GitHub-Secrets. Den Ordner danach sofort an einem zweiten Ort sichern: Ohne diesen Schlüssel lassen sich installierte Apps nie wieder aktualisieren. Sind nur die Secrets verloren, setzt `scripts/setup-signing.sh --upload-only` sie neu.

Das macht nur der Besitzer des Repos, ein einziges Mal. **Veröffentlichen kann danach jeder Collaborator mit Schreibrecht**, ohne den Schlüssel zu besitzen: Product CI signiert auf GitHub, damit passt jedes Update zur installierten App. Ein selbst gebautes APK ist anders signiert und lässt sich nicht über die veröffentlichte App installieren, dafür die alte vorher deinstallieren.

Schreibrecht nur an Leute vergeben, denen du vertraust: Wer Workflows ändern darf, kommt technisch auch an die Secrets.

Zum Veröffentlichen auf GitHub unter **Actions → Product CI → Run workflow** oder aus der Konsole:

```bash
gh workflow run product.yml -f bump=patch -f notes="Neu: …; Behoben: …"
```

| Feld | Bedeutung |
|---|---|
| `bump` | `patch` (0.1.0 → 0.1.1, Vorgabe), `minor` (→ 0.2.0) oder `major` (→ 1.0.0). Ohne Tag ergibt `minor` die 0.1.0. |
| `notes` | Notizen für den Update-Dialog, mehrere Punkte mit `;` getrennt. Leer: GitHub erzeugt sie aus den Commits. |

Es gibt drei Pipelines. Die beiden zum Veröffentlichen laufen nur auf `main` und haben dieselben Felder:

| Pipeline | Start | Was sie macht |
|---|---|---|
| **CI** | bei jedem Push auf `main` und jedem Pull Request | baut alles, Lint und Lizenztexte, veröffentlicht nichts |
| **Product CI** | von Hand | alles aus der CI, danach veröffentlichen |
| **Publish CI** | von Hand | nur veröffentlichen, ohne Tests und Lint |

```bash
gh workflow run publish.yml -f bump=patch -f notes="Behoben: …"
```

Beim Veröffentlichen prüft die Pipeline die Secrets, erstellt das signierte APK, kontrolliert Signatur, Version, Paketnamen und Symbol, setzt den Tag und legt das Release mit `Better-AirPlay.apk` und `Better-AirPlay.apk.sha256` an. Publish CI ist für kleine, schon geprüfte Änderungen gedacht: Es veröffentlicht auch dann, wenn die CI für den Commit rot ist.

## TODO: Tests

Es gibt noch **keine automatischen Tests**. Das ist Absicht: Sie kommen als eigenes Paket, sobald die App steht. Bis dahin prüft die CI nur, dass alles baut und Lint nichts findet.

- [ ] Unit-Tests für `core`
- [ ] Gherkin-Szenarien auf Deutsch mit Cucumber-JVM und eigenem FakeGitHub
- [ ] Integrationstests mit dem Simulator
- [ ] E2E-Tests im TV-Emulator
- [ ] Abdeckung von 90 % als Gate in der CI
- [ ] JUnit-Berichte und Badge
- [ ] Diesen Abschnitt durch eine kurze Beschreibung der Teststrategie ersetzen

Fertiger Prompt für die nächste KI:

```text
Du arbeitest im Repository HappyViet2003/Better-AirPlay (Kotlin, AirPlay-Empfänger für Fire TV).
Module: core (Protokoll und Updates, reines Kotlin), app (Android), simulator (simulierter Mac).
Es gibt noch keine Tests. Baue die komplette Teststrategie auf und bringe sie in der CI zum Laufen.

Vorgehen
- Lies zuerst README.md, core/, simulator/ und .github/workflows/.
- Arbeite in dieser Reihenfolge: Unit-Tests, Gherkin, Integration, E2E, Gate. Nach jedem Schritt muss die CI grün sein.
- Findet ein Test einen Fehler, behebe die Ursache im Code. Schwäche nie den Test ab und nimm nichts still aus der Abdeckung.
- Kein Thread.sleep als Synchronisation: Uhr, Zufall, Netz und Dateien von außen hineingeben, freie Ports benutzen.
- Keine echten Anfragen an GitHub oder andere Dienste. Keine echten Schlüssel, für Signaturen Wegwerfschlüssel im Test erzeugen.
- Testnamen und Kommentare auf Deutsch, mit echten Umlauten.

1. Unit-Tests für core (JUnit 5, core/src/test)
- RTSP: Anfragen lesen und Antworten schreiben, CSeq, HTTP/1.1 und RTSP/1.0, geteilte und zu große Nachrichten, kaputte Kopfzeilen
- Plist: Hin- und Rückweg, /info, SETUP 1 und 2, fehlerhafte und zu große Daten
- Pairing: pair-setup, pair-verify mit falscher Signatur, bekannte und unbekannte Sender
- PIN: SRP in drei Schritten, richtige und falsche PIN, Sperre nach 10 Fehlversuchen
- Krypto: Ableitung der Schlüssel, AES-CTR läuft über mehrere Bilder weiter, AES-CBC für Ton beginnt je Paket neu, feste Testvektoren
- SPS: Auflösung und Beschnitt, abgeschnittene und böswillige Daten
- FramePool: Wiederverwendung, Speichergrenze, Rückgabe nach Fehlern, mehrere Threads
- PlayoutClock: Versatz, Puffer, wanderndes Fenster, Sprünge der Senderuhr, reset
- Audio-Reorder: vertauschte, doppelte, fehlende und nachgeforderte Pakete, Überlauf der Sequenznummer
- Updater: ReleaseVersion (Vergleich, alpha, ungültig), GitHubReleaseSource (200, 404, Limit, kaputtes JSON, fehlende Dateien),
  UpdateMonitor (Zeitplan, erneuter Versuch, überspringen), UpdatePackage (Prüfsumme, Größe, Abbruch, Reste aufräumen)

2. Gherkin auf Deutsch mit Cucumber-JVM (Vorbild: github.com/HappyViet2003/Monitor-Maintainer,
   tests/MonitorMaintainer.Specs/Features/*.feature und tests/Shared/FakeGitHub.cs)
- Eigenes Modul tests/specs, Szenarien in tests/specs/src/test/resources/Features/*.feature, erste Zeile "# language: de"
- Eigener FakeGitHub: lokaler HTTP-Server oder ersetzte HTTP-Schicht mit Releases, Notizen, APK und .sha256, dazu offline, 404 und falsche Prüfsumme
- Szenarien aus Sicht des Nutzers, ohne Klassennamen

3. Integrationstests mit dem Modul simulator
- AirPlayReceiver im selben Prozess auf freien Ports starten, Senken durch zählende Attrappen ersetzen
- Die Szenarien des Befehls "selftest" als einzelne Tests übernehmen, statt sie zu kopieren
- Danach prüfen, dass keine Threads und Sockets übrig bleiben

4. E2E im Android-TV-Emulator (GitHub-Runner mit KVM, API 30 und die höchste API, die die App unterstützt)
- Der Software-Decoder von API 30 hält Bilder zurück und bricht nach rund 6 s Stillstand ab, das ist kein Fehler der App
- App installieren, Simulator auf dem Host verbindet per weitergeleitetem Port, Bild und Zähler prüfen, Screenshot bei Fehlern
- Update gegen den FakeGitHub bis zum Installationsdialog
- Eigener Job, der bei jedem Push auf main und vor jedem Release läuft

Szenarien, die auf mindestens einer Ebene vorkommen müssen
- Verbinden, Trennen, sofort neu verbinden, zweiter Mac während einer Übertragung
- Ton und A/V-Sync: AAC-ELD, AAC-LC, ALAC, Lautstärke, stumm, Fehler beim Ton lässt das Bild weiterlaufen
- PIN richtig, falsch, Sperre, bekannter Mac ohne PIN
- Netzverlust und Rückkehr, danach wieder sichtbar
- App im Hintergrund und wieder vorn, Bildfläche weg und wieder da
- Auflösungswechsel während der Übertragung
- Bildstillstand über mehrere Minuten ohne Abbruch
- Pause und Fortsetzung ohne neues Keyframe (simulator --pause), auch länger als 6 Sekunden
- WLAN-Schwankung: Verzögerung, Stau, verlorene und vertauschte Tonpakete, der Puffer wächst und schrumpft wieder (AdaptiveBuffer)
- Updates: neue Version, gleiche Version, 404, falsche Prüfsumme, falsche Signatur, offline und später erneut, überspringen,
  Dialog nie während der Übertragung

5. Abdeckung und CI
- Kover oder JaCoCo über core, simulator und die Logik in app, mindestens 90 % Zeilen und Zweige, darunter schlägt die CI fehl
- Ausgenommen sind nur reine Android-Hüllen ohne Logik, einzeln begründet
- ci.yml: Tests vor dem Bauen, JUnit-Berichte und Abdeckung als Artefakt, Zusammenfassung im Lauf, Badge in der README
- product.yml ruft ci.yml schon auf, damit gilt das Gate auch für Releases

Wiederverwendbar: PhairPlay (https://github.com/mazer666/PhairPlay, Apache-2.0) hat unter
app/src/test/kotlin/com/phairplay/airplay/** passende Tests und Testdaten, z. B. für Plist, Pairing, PIN, SPS, RTSP, ALAC und FairPlay.
Anpassen statt blind kopieren und in übernommene Dateien diese Zeile oben einfügen:
// Teilweise aus PhairPlay (https://github.com/mazer666/PhairPlay), Apache-2.0, stark angepasst.

Fertig ist es, wenn die CI mit allen Ebenen und dem 90-%-Gate grün ist, ein absichtlich eingebauter Fehler je Ebene auffällt
und der Abschnitt "TODO: Tests" in der README durch eine kurze Beschreibung der Teststrategie ersetzt ist.
```

## Mitwirkende

- [HappyViet2003](https://github.com/HappyViet2003): Idee, Entwicklung und Veröffentlichung
- [cookiegeschmack](https://github.com/cookiegeschmack): Bedienung, Hilfe und Fehlerbehebungen

## Lizenz und Herkunft

Better-AirPlay steht unter der [GPL-3.0](LICENSE). Teile stammen aus [PhairPlay](https://github.com/mazer666/PhairPlay) (Apache-2.0), der Code für FairPlay aus [RPiPlay](https://github.com/FD-/RPiPlay) (GPL-3.0). Alle Quellen und Lizenzen stehen in [NOTICE](NOTICE).

Better-AirPlay ist kein Produkt von Apple und steht in keiner Verbindung zu Apple oder Amazon. AirPlay ist eine Marke von Apple.
