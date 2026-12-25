# HealthLog Android Sync: Konzept

Stand 28.11.2026. Begonnen als Recherche und Entwurf vor der ersten Zeile Code; das Gerüst der App steht inzwischen, die Nachträge am Ende beschreiben, was seitdem dazugekommen ist. Grundlage sind die offizielle Android- und Health-Connect-Doku, die Google-Play-Hilfe und der Server-Stand auf `origin/release/v1.50.0` (Commit ba7345ac3 vom 28.11.).

## Ziel

Android-Nutzer sollen ihre Gesundheitsdaten genauso selbstverständlich in HealthLog sehen wie iPhone-Nutzer ihre Apple-Health-Daten. Eine zweite vollständige App kommt dafür nicht in Frage, sie wäre neben Server und iOS-App nicht zu pflegen.

Gebaut werden soll deshalb eine kleine Android-App, die genau eine Sache kann: Daten aus Health Connect im Hintergrund lesen und an den eigenen HealthLog-Server schicken. Sie zeigt keine Charts, kennt keine Medikamente und keinen Coach. Wer seine Daten ansehen will, nutzt die Weboberfläche des Servers, die auf dem Handy als PWA ohnehin gut läuft. Die App ist ein Zubringer, kein Produkt.

## Was die Recherche ergeben hat

### Health Connect ist der Weg, „Google Health“ ist etwas anderes

Auf Android ist Health Connect die eine Stelle, an der Gesundheitsdaten auf dem Gerät zusammenlaufen. Seit Android 14 ist es Teil des Betriebssystems (ein Framework-Modul, das über Play-Systemupdates aktualisiert wird), auf Android 9 bis 13 ist es eine eigene App aus dem Play Store ([Get started](https://developer.android.com/health-and-fitness/health-connect/get-started)). Samsung Health, Withings, Oura, Garmin Connect, Fitbit, Google Fit-Nachfolger, Blutdruck- und Blutzucker-Apps schreiben dorthin. Wer Health Connect liest, bekommt also das, was auf iOS HealthKit liefert. Das SDK ist `androidx.health.connect:connect-client`, stabil in 1.1.0, aktuell 1.2.0-alpha06; ab 1.1.0 braucht es `compileSdk = 36` und AGP 8.9.1.

Die **Google Health API** (`health.googleapis.com/v4`) ist dagegen eine Cloud-API und der Nachfolger der Fitbit Web API, die Google am 30.10.2026 abgeschaltet hat. Sie liefert laut Google den „first party stream“ aus Fitbit- und Pixel-Geräten plus manuelle Einträge ([About the Google Health API](https://developers.google.com/health/about)). Daten anderer Apps aus Health Connect auf dem Handy stecken nach heutigem Stand nicht darin. Google kündigt zwar an, Datentypen „bis zur Parität mit Health Connect“ nachzuziehen, für Q4 2026 und Q1 2027, aber das betrifft die Typen, nicht die Quellen. Alle Scopes dieser API sind „Restricted“, ein veröffentlichter OAuth-Client braucht Googles Sicherheitsprüfung. Der HealthLog-Server hat diese Anbindung bereits (siehe unten), sie bleibt für Fitbit- und Pixel-Nutzer richtig, ersetzt aber keinen Health-Connect-Leser.

### Datentypen

Health Connect deckt alles ab, was HealthLog heute aus Apple Health verarbeitet ([Data types](https://developer.android.com/health-and-fitness/health-connect/data-types)). Für die Fragen aus dem Auftrag: Schritte (`StepsRecord`), Herzfrequenz als Serie (`HeartRateRecord`), Ruhepuls (`RestingHeartRateRecord`), HRV als RMSSD (`HeartRateVariabilityRmssdRecord`), Schlaf mit Phasen (`SleepSessionRecord`), Gewicht, Körperfett, Magermasse, Blutdruck mit Körperhaltung und Messort, Blutzucker mit Mahlzeitbezug, Sauerstoffsättigung, Körpertemperatur, Hauttemperatur als Abweichungsserie, Atemfrequenz, VO2max, Training (`ExerciseSessionRecord` mit gut 60 Sportarten, Strecke über eine eigene Berechtigung), aktive und gesamte Kalorien, Distanz, Stockwerke, Flüssigkeit und Ernährung mit allen Mikronährstoffen, Zyklusdaten, Achtsamkeit. Einige neuere Typen (Hauttemperatur, Achtsamkeit, Aktivitätsintensität, geplante Trainings) hängen an Feature-Flags, die die App zur Laufzeit abfragen muss.

### Lesen im Hintergrund

Das geht, mit einer eigenen Berechtigung `android.permission.health.READ_HEALTH_DATA_IN_BACKGROUND`, die der Nutzer ausdrücklich erteilen muss und jederzeit entziehen kann ([Read data](https://developer.android.com/health-and-fitness/health-connect/read-data)). Ob sie auf einem Gerät verfügbar ist, hängt an der installierten Health-Connect-Version; die App prüft das mit `getFeatureStatus(FEATURE_READ_HEALTH_DATA_IN_BACKGROUND)` ([Feature availability](https://developer.android.com/health-and-fitness/health-connect/features/availability)). Ohne diese Berechtigung darf eine App nur im Vordergrund lesen. Googles eigenes Beispiel für den Hintergrund ist genau unser Fall: ein `CoroutineWorker`, als `PeriodicWorkRequest` stündlich über WorkManager eingeplant.

WorkManager ist dafür das richtige Werkzeug, aber „stündlich“ ist ein Wunsch, kein Versprechen. Das Minimum für periodische Arbeit liegt bei 15 Minuten. Im Doze-Zustand wird Arbeit in Wartungsfenster verschoben. Entscheidend sind die App-Standby-Buckets ([Power details](https://developer.android.com/topic/performance/power/power-details)): Eine App im Bucket „Working set“ bekommt etwa zehn Minuten Laufzeit je vier Stunden, „Frequent“ zehn Minuten je zwölf Stunden, „Rare“ zehn Minuten am Tag und dann **kein Netz** für Hintergrundjobs, „Restricted“ einen Lauf am Tag. Eine App, die man nie öffnet, rutscht mit der Zeit nach unten. Beim Laden gelten die Grenzen nicht (außer für „Restricted“). In der Praxis heißt das: Auf einem Handy, das nachts lädt, synchronisiert die App mindestens einmal täglich verlässlich, tagsüber je nach Bucket alle paar Stunden. Für Gesundheitsdaten, die in HealthLog meist tageweise ausgewertet werden, reicht das. Hersteller wie Samsung und Xiaomi verschärfen das mit eigenen Akku-Optimierungen; die App sollte den Nutzer einmal bitten, sie davon auszunehmen.

### Inkrementell lesen und die 30 Tage

Health Connect hat ein Änderungsprotokoll ([Synchronize data](https://developer.android.com/health-and-fitness/health-connect/sync-data)). Mit `getChangesToken` holt sich die App je Datentyp ein Token, `getChanges` liefert danach alle Einfügungen, Änderungen und Löschungen seit diesem Token und ein neues Token. Löschungen kommen nur mit der Record-ID, ohne Typ; deshalb empfiehlt Google ein Token je Datentyp. Ein ungenutztes Token verfällt nach 30 Tagen. Für diesen Fall rät Google, ab dem letzten erfolgreichen Lesezeitpunkt neu zu lesen und über die Record-IDs zu entdoppeln. Das passt gut, weil der Server ohnehin über stabile IDs entdoppelt.

Ohne weitere Berechtigung sieht eine App nur Daten bis 30 Tage vor der ersten Erlaubnis. Für die ganze Vorgeschichte gibt es `android.permission.health.READ_HEALTH_DATA_HISTORY`. Wird die App deinstalliert, fallen alle Berechtigungen weg, und nach einer Neuinstallation zählt die 30-Tage-Grenze ab dem neuen Datum.

### Play Store

Jede App, die Health-Connect-Berechtigungen nutzt, braucht im Play Console die **Health apps declaration**: welche Gesundheitsfunktionen sie bietet und für jeden einzelnen Datentyp eine ausführliche Begründung ([Publish your health app](https://developer.android.com/health-and-fitness/health-connect/publish)). Dazu kommen das Data-Safety-Formular und eine Datenschutzerklärung, die auf der Store-Seite steht und identisch in der App angezeigt wird, wenn der Nutzer in Health Connect auf „Datenschutzerklärung“ tippt. Ohne Freigabe sieht ein Nutzer der veröffentlichten App beim Verbinden nur einen Fehlerdialog. Die Freigabe gilt je Paketname, nicht je Version; neue Datentypen heißen neue Erklärung.

Googles Richtlinie ([Health Permissions FAQ](https://support.google.com/googleplay/android-developer/answer/12991134)) verlangt das Minimum an Datentypen, Verschlüsselung bei Übertragung und Speicherung, keine Weitergabe an Dritte ohne ausdrückliche Einwilligung, und sie enthält einen Satz, den wir ernst nehmen müssen: „Do not access data obtained through Android health permissions using headless apps.“ Eine App ganz ohne Oberfläche wäre also angreifbar. Unsere App hat deshalb eine sichtbare, wenn auch kleine Oberfläche mit Startsymbol, Status und Einstellungen. Ein Vorbild gibt es: [Health Connect to Webhook](https://github.com/mcnaveen/health-connect-webhook) macht fast dasselbe (Health Connect lesen, an frei wählbare URLs schicken) und ist im Play Store.

Für Marcs Konto kommt eine Hürde dazu: Persönliche Entwicklerkonten, die nach dem 13.11.2023 angelegt wurden, müssen vor der Produktionsfreigabe einen geschlossenen Test mit mindestens zwölf Testern über 14 Tage fahren ([Play Console Hilfe](https://support.google.com/googleplay/android-developer/answer/14151465)). Organisationskonten sind ausgenommen, brauchen aber eine D-U-N-S-Nummer.

### Open Source und selbst gehostete Server

Für Google ist das kein Sonderfall, solange die Erklärungen stimmen. Wichtig ist, ehrlich zu beschreiben, wohin die Daten gehen: an den Server, den der Nutzer selbst einträgt, nie an den Entwickler. Im Data-Safety-Formular würde ich die Daten trotzdem als „erhoben, nicht geteilt, verschlüsselt übertragen, löschbar“ angeben, weil sie das Gerät verlassen; das ist die vorsichtige Lesart. Der Prüfer braucht einen funktionierenden Zugang. Der öffentliche Demo-Server blockt im `DEMO_MODE` Schreibzugriffe, für die Prüfung braucht es also ein eigenes Prüfkonto, das schreiben darf.

### F-Droid und Sideload

Health Connect ist nicht an den Play Store gebunden. Mehrere Apps auf F-Droid lesen Health Connect, etwa [OpenVitals](https://f-droid.org/en/packages/tech.mmarca.openvitals/) (AGPL, mit Hintergrund-Leseberechtigung im Manifest) und [Health Disconnect](https://f-droid.org/en/packages/com.monkopedia.healthdisconnect), außerdem [Gadgetbridge](https://gadgetbridge.org/basics/integrations/health-connect/). Die Play-Erklärung regelt den Zugriff für Apps, die über Play verteilt werden. Ein Forenbericht von GrapheneOS beschreibt allerdings einen Fall, in dem eine seitlich installierte App den Berechtigungsdialog nie bekam ([Diskussion](https://discuss.grapheneos.org/d/26322-sideloaded-app-fails-to-launch-health-connect-permission)); das ist dort vermutlich eine Eigenheit des abgeschotteten Play-Profils, aber es gehört in die erste Probe auf echter Hardware.

Ein neuer Faktor ist Googles **Entwickler-Verifizierung**: Seit Herbst 2026 sollen Apps auf zertifizierten Android-Geräten nur noch von registrierten Entwicklern stammen, auch außerhalb von Play. Für Nutzer, die trotzdem unverifizierte Apps installieren wollen, gibt es einen „Advanced flow“ mit Entwicklermodus, Neustart und einem Tag Wartezeit, und Entwickler können ohne Ausweis an bis zu 20 Geräte verteilen ([Android Developers Blog, März 2026](https://android-developers.googleblog.com/2026/03/android-developer-verification.html), Kritik von [F-Droid](https://f-droid.org/en/2026/02/24/open-letter-opposing-developer-verification.html)). Für HealthLog heißt das: Marc muss sich ohnehin als Entwickler verifizieren, wenn die App ohne Hürde installierbar sein soll, egal über welchen Weg. Damit verliert der Sideload-Weg seinen Hauptvorteil, Googles Prüfung zu umgehen.

## Was der Server schon kann

Das ist der wichtigste Befund, und er macht die App deutlich kleiner als gedacht.

**Health-Connect-Export (seit 1.42).** `POST /api/import/health-connect-export` nimmt die ZIP-Datei an, die Health Connect unter „Exportieren und importieren“ erzeugt. Darin liegt eine Kopie der Health-Connect-Datenbank. Der Importer (`src/lib/import/health-connect/`) bildet sie vollständig auf HealthLog ab: Gewicht, Fett, Blutdruck, Ruhepuls, HRV, SpO2, Atemfrequenz, Temperatur, VO2max, Blutzucker mit Kontext, Puls minütlich für 90 Tage und stündlich davor, Tagessummen für Schritte, Kalorien und Distanz, Schlafphasen, Trainings, Zyklus, Flüssigkeit und Nährstoffe. Er wählt bei mehreren Apps je Tag und Kategorie eine Quelle nach der Prioritätenliste aus Health Connect, lässt Apps aus, die HealthLog schon direkt anbindet (`skip-packages.ts`: Withings, Oura, Polar, WHOOP, Google Health), und schreibt alles mit `source = HEALTH_CONNECT` und der ID `hc:<uuid>` des Health-Connect-Records. Doku: `docs/integrations/health-connect.md`.

**`health-connect-remote` (1.50).** Das ist der Schlüssel aus der Integrationsübersicht, nach dem gefragt war. Gemeint ist kein Live-Sync, sondern: Health Connect legt den geplanten Export täglich in einen Cloud-Ordner, und der Server holt die Datei selbst per WebDAV oder Nextcloud ab, etwa alle sechs Stunden, mit ETag, Hash-Abgleich und Backoff. Routen `GET/PUT/DELETE /api/import/health-connect-remote` und `POST /api/import/health-connect-remote/fetch`, Job-Queue `health-connect-remote-fetch`. Der Abruf erscheint in `GET /api/integrations/status` als Verbindung `health-connect-remote`. Für Google Drive verweist die Doku auf rclone als WebDAV-Brücke.

**Google Health (seit 1.27).** `src/lib/google-health/` und `/api/google-health/*` holen per OAuth Fitbit- und Pixel-Daten aus der Cloud. Jeder Nutzer bringt seinen eigenen Google-Cloud-Client mit, im Modus „Testing“, damit keine Sicherheitsprüfung nötig ist; der Preis ist ein Refresh-Token, das nach sieben Tagen verfällt.

**Die iOS-Schnittstellen.** `POST /api/measurements/batch` ist der Apple-Health-Eingang, bis 500 Einträge, mit `Idempotency-Key` und Entdopplung über `(userId, type, source, externalId)`. Er erwartet aber HealthKit-Bezeichner (`hkIdentifier`) und lässt als Quelle nur `APPLE_HEALTH` und `MANUAL` zu. `POST /api/workouts/batch` ist das Gegenstück für Trainings. `DELETE /api/measurements/by-external-ids` löscht weich, aber nur Zeilen mit Quelle `APPLE_HEALTH`. `GET /api/sync/state` ist der Handschlag der iOS-App. Angemeldet wird iOS über den PKCE-Webfluss `/api/auth/native/login` und `/api/auth/native/token` mit der fest eingebauten Rücksprungadresse `healthlog://login-callback`; Geräte meldet `POST /api/devices` mit APNs-Token an. Für fremde Zubringer gibt es schmale Tokens (`POST /api/tokens/measurements` mit Scope `measurements:write`, analog `workouts:write`), deren Zeilen als `EXTERNAL` landen. FCM kennt der Server nicht, wohl aber ntfy als Meldeweg.

Daraus folgt: Die ganze Zuordnungslogik von Health Connect zu HealthLog existiert und ist getestet. Es fehlt nur ein Eingang, über den ein Handy dieselben Records einzeln und laufend schickt statt als Datenbankdatei.

## Empfohlene Variante

**Eine kleine Kotlin-App liest Health Connect im Hintergrund über das Änderungsprotokoll und schickt die Records möglichst roh an einen neuen Server-Eingang, der den vorhandenen Health-Connect-Mapper benutzt. Verteilt wird über Google Play, mit zusätzlichem APK auf GitHub.**

Der Kern der Begründung ist die Arbeitsteilung „dünner Client, kluger Server“. Die App übersetzt nichts in HealthLog-Begriffe, sie reicht Health-Connect-Records mit ihrer ID, Herkunfts-App und Zeitzone weiter. Ob ein Wert zu `HRV_RMSSD` wird, wie Schlafphasen heißen und welche App bei Doppelungen gewinnt, entscheidet der Server mit genau dem Code, der heute die Exporte verarbeitet. Wenn sich die Abbildung ändert, ändert sich der Server, und die App braucht kein Update und keine neue Play-Prüfung. Das ist das, was eine Android-App für Marc überhaupt wartbar macht.

Der zweite Grund sind die IDs. Der Export-Importer schlüsselt jede Zeile über die UUID des Health-Connect-Records. Die Live-App liest dieselben Records und bekommt dieselbe UUID als `metadata.id`. Damit greifen Export, WebDAV-Abruf und Live-Sync ineinander, ohne doppelt zu zählen: Wer heute einen Export hochgeladen hat und morgen die App installiert, bekommt nur das Neue. Das muss in der ersten Probe belegt werden (siehe offene Fragen), ist aber naheliegend, weil der Export eine Kopie derselben Datenbank ist.

Play statt nur Sideload, weil die Zielgruppe gerade die Android-Nutzer sind, die keine APKs installieren wollen, und weil die Entwickler-Verifizierung den Sideload-Weg ohnehin nicht mehr frei macht. Das APK auf GitHub (für Obtainium) bleibt für Tester und für Leute ohne Play-Dienste. F-Droid ist möglich, weil das Health-Connect-SDK quelloffen ist und die App ohne Firebase auskommt, aber nicht nötig für die erste Version.

### Verworfene Varianten

**Nur Cloud, ohne App (Google Health API).** Ist schon gebaut und bleibt für Fitbit und Pixel sinnvoll. Für alle anderen Android-Nutzer hilft sie nicht, weil Samsung Health, Withings-App oder Blutzucker-Apps dort nicht ankommen. Dazu kommen die Hürden für Selbsthoster: eigener Google-Cloud-Client je Nutzer, sieben Tage Token-Laufzeit im Testmodus, Restricted Scopes mit jährlicher Prüfung bei Veröffentlichung.

**Nur Export und WebDAV (`health-connect-remote`).** Ist ebenfalls gebaut und bleibt der Weg für Leute, die gar keine weitere App wollen. Als Hauptweg taugt er nicht: höchstens tägliche Aktualität, immer die ganze Datenbank als Datei, der Umweg über eine Cloud (Health Connect speichert den Export nicht lokal), WebDAV-Zugangsdaten, für Google Drive sogar rclone. Das ist für Marcs Zielgruppe zu viel Bastelei.

**Fremde Brücke wie „Health Connect to Webhook“.** Funktioniert technisch, aber das Datenformat gehört einem Dritten, die Lizenz ist AGPL mit einem Zusatz, der kommerzielle Weiterverteilung einschränkt, und die App schickt laut Beschreibung vor allem aggregierte Werte. Ein Server-Adapter für ein fremdes Format, das sich jederzeit ändern kann, wäre Wartung ohne Kontrolle. Andere Projekte wie HCGateway bringen einen eigenen Server mit und passen nicht.

**Den Apple-Eingang mitbenutzen.** Man könnte in der App HealthKit-Bezeichner vortäuschen und an `/api/measurements/batch` schicken. Dann stünde `APPLE_HEALTH` an Android-Daten, die Entdopplung gegen den Export bräche (andere Quelle, andere IDs), und jede Abbildungsänderung müsste in die App. Verworfen.

**Vollständige Android-App.** Von Marc ausgeschlossen, zu Recht.

**Push für „jetzt synchronisieren“.** Siehe unten; für die erste Version verworfen.

## Architektur der Minimal-App

### Rahmen

Ein Gradle-Modul, Kotlin, Jetpack Compose für vier Bildschirme, `connect-client` 1.1.0 stabil, WorkManager, kotlinx.serialization und OkHttp für das Netz, DataStore für Einstellungen. Keine Google-Play-Dienste, kein Firebase, keine Analyse, keine Kamera-Bibliothek. `minSdk 28` (Android 9, die Untergrenze von Health Connect; ursprünglich war 34 geplant). Auf Android 9 bis 13 ist Health Connect die App aus dem Play Store, Hintergrund- und Verlaufslesen gibt es dort seit `connect-client` 1.1.0-alpha11 bei aktueller Health-Connect-App. Ein Codepfad für alle Versionen: Beim Start und vor jedem Lauf prüft die App `getSdkStatus` und per `getFeatureStatus` beide Lese-Features. Fehlt Health Connect oder ist es zu alt, führt sie in den Play Store; fehlt eines der Features, sperrt sie mit einem klaren Hinweis, statt nur einen Teil der Daten zu holen. `targetSdk` muss jährlich angehoben werden, das ist Play-Pflicht.

Das Manifest braucht die `READ_*`-Berechtigungen der gewählten Typen, `READ_HEALTH_DATA_IN_BACKGROUND`, optional `READ_HEALTH_DATA_HISTORY`, `INTERNET`, die `<queries>`-Angabe für das Health-Connect-Paket und die Pflicht-Activity, die auf `ACTION_SHOW_PERMISSIONS_RATIONALE` und auf Android 14 als `activity-alias` auf `VIEW_PERMISSION_USAGE` die Datenschutzerklärung zeigt. Keine Schreibberechtigungen: Die App schreibt nie nach Health Connect. Das hält die Play-Erklärung kurz und schließt Schleifen aus.

### Oberfläche

**Verbinden.** Ein Feld für die Server-Adresse und ein Knopf „Mit HealthLog verbinden“. Bequemer ist der Weg über die Weboberfläche: Unter Einstellungen, Integrationen, „Android-Gerät verbinden“ zeigt der Server einen QR-Code mit einem Link `healthlog-sync://pair?server=…&code=…`. Die System-Kamera öffnet damit die App, die den Einmalcode gegen ein Token tauscht. So braucht die App keinen Login-Dialog, keine Passwörter, keine Passkeys und keine Zwei-Faktor-Logik, und das Token taucht nie auf einem Bildschirmfoto auf.

**Berechtigungen.** Eine Liste der Datentypen mit Schaltern, darunter der Knopf, der den Health-Connect-Dialog öffnet, dann die Bitte um Hintergrund-Lesen, um den Verlauf und um die Ausnahme von der Akku-Optimierung. Jede Bitte mit einem Satz, warum.

**Status.** Letzte erfolgreiche Übertragung, je Typ die Zahl der übertragenen Werte und der Stand des Erstimports, ein Knopf „Jetzt synchronisieren“. Fehler stehen als Klartext da: Server nicht erreichbar, Token widerrufen, Berechtigung entzogen, Health Connect veraltet. Bei einem Fehler, den nur der Nutzer beheben kann, eine einzige Benachrichtigung, keine Wiederholungen.

**Einstellungen.** Nur im WLAN übertragen, Verbindung trennen (löscht Token und Sync-Stand, lässt die Daten auf dem Server), Datenschutzerklärung, Version.

### Der Worker

Ein `CoroutineWorker`, eindeutig eingeplant als periodische Arbeit alle 60 Minuten mit der Bedingung „Netz vorhanden“, zusätzlich als einmalige Arbeit beim Öffnen der App und auf Knopfdruck. Ein Lauf geht so:

Er prüft zuerst, ob Health Connect verfügbar ist, welche Berechtigungen erteilt sind und ob das Hintergrund-Lesen verfügbar ist. Fehlt etwas, schreibt er den Grund in den Status und hört auf.

Für jeden erlaubten Typ ohne gespeichertes Token beginnt der Erstimport. Wichtig ist die Reihenfolge: zuerst `getChangesToken` holen und speichern, dann rückwärts in Fenstern lesen, zuerst eine Woche und in dünnen Zeiten immer weiter, bis die Grenze erreicht ist (30 Tage oder mit Verlaufsberechtigung so weit der Server es möchte). So geht nichts verloren, was während des Imports dazukommt. Der Erstimport darf über viele Läufe verteilt sein; der Fortschritt steht je Typ in der lokalen Datenbank.

Für jeden Typ mit Token liest er `getChanges` in einer Schleife bis `hasMore = false`. Einfügungen und Änderungen werden als Records gesammelt, Löschungen als IDs. Stündlich in Pakete bis 500 Einträge, jedes mit eigenem `Idempotency-Key`. Das neue Token wird **erst nach der Bestätigung des Servers** gespeichert. Bricht der Lauf ab, wiederholt der nächste dasselbe Paket, und der Server entdoppelt.

Für Summentypen (Schritte, aktive Kalorien, Distanz, Stockwerke) schickt die App keine Einzel-Records, sondern Tagessummen über `aggregate()`, neu berechnet für jeden Tag, den eine Änderung berührt. Der Grund: Nur Health Connect selbst kennt die Prioritätenliste des Nutzers und rechnet Handy und Uhr nicht doppelt. Googles Doku rät ausdrücklich dazu. Das ist die einzige Stelle, an der die App mehr tut als weiterreichen.

Verfällt ein Token (nach 30 Tagen ohne Lauf, etwa nach langer Funkstille), holt sich die App ein frisches Token und liest den Verlauf noch einmal, in denselben Fenstern und mit demselben gespeicherten Stand wie der Erstimport. Gesendet wird, was Health Connect seit dem letzten Lauf aufgenommen oder geändert hat (`lastModifiedTime`), gleich wann gemessen wurde. Löschungen aus der Lücke bleiben dabei unerkannt. Tagessummen gehen noch einmal hinaus, aber nur von Tagen, die Health Connect noch ganz hat: Löscht es alte Daten von selbst (nach frühestens 90 Tagen), ist der älteste Tag angeschnitten, und seine gespeicherte Summe ist die bessere. Der Server entdoppelt über `hc:<uuid>`.

Herzfrequenz kommt als Serie mit vielen Samples je Record. Die App schickt die Samples roh, der Server legt wie beim Import minütliche Werte für 90 Tage und stündliche davor an. Bei einem Erstimport mit Verlauf über Jahre ist das viel; dafür begrenzt der Server über den Zustandsendpunkt, wie weit die App für Puls zurückgeht.

Auf Rate-Limits von Health Connect (eine `IllegalStateException` oder `RemoteException` mit Quota-Hinweis) wartet der Worker eine halbe Stunde, statt sofort weiterzumachen und das Kontingent weiter aufzubrauchen. Auf 429 und 5xx vom Server wartet er so lange, wie `Retry-After` sagt, sonst mit exponentiellem Backoff. 401 setzt den Status auf „neu verbinden“ und stoppt die periodische Arbeit.

### Push für „jetzt synchronisieren“

In der ersten Version gibt es keinen Push. Der Nutzen ist klein: Health Connect selbst benachrichtigt keine App über neue Daten, ein Push könnte also nur einen Lauf anstoßen, den WorkManager ohnehin bald macht, und hohe Priorität ohne sichtbare Benachrichtigung stuft Android seit Version 13 herab. Für später gibt es einen sauberen Weg ohne Firebase-Projekt und ohne Relay: Web Push mit dem VAPID-Schlüssel des eigenen Servers, das HealthLog für Browser schon spricht.

Hier stand bis zum 23.12.2026, FCM verlange für jeden selbst gehosteten Server ein eigenes Firebase-Projekt oder einen zentralen Relay-Dienst. Das gilt nur für Googles eigene Bibliothek `firebase-messaging`. FCM nimmt Web Push von jedem Server an, der sich mit seinem VAPID-Schlüssel ausweist ([Chrome](https://developer.chrome.com/blog/web-push-interop-wins)); so erreichen Webseiten Chrome auf Android. Die freien UnifiedPush-Bibliotheken `connector` und `embedded-fcm-distributor` melden eine App auf demselben Weg bei den Play-Diensten an ([UnifiedPush](https://unifiedpush.org/news/20250131_push_for_decentralized/)). Auf einem Telefon ohne Play-Dienste übernimmt mit demselben Code ein installierter Verteiler wie ntfy. Zwei Vorbehalte bleiben: Google beschreibt den Weg nur für Browser, und auf einem Gerät ausprobiert ist er hier noch nicht. Die Telefone brauchen ein Token mit mehr Rechten, denn das der App darf keine Meldungen abonnieren.

## Server-Seite: Vertragsentwurf

Neu ist ein kleiner Satz Routen unter `/api/health-connect/`, eine neue Token-Art und eine Verbindung in der Übersicht. Alles Übrige existiert.

### Koppeln

`POST /api/tokens/health-connect` (Web-Sitzung, mit der üblichen Bestätigung bei älterer Sitzung) legt einen Einmalcode an, gültig zehn Minuten, und liefert den Link für den QR-Code.

`POST /api/health-connect/pair` nimmt `{ code, installId, deviceModel, appVersion }` und gibt `{ token, tokenExpiresAt, server: { version, features } }` zurück. Das Token hat einen neuen, schmalen Scope `health-connect:write`, den nur die Routen unter `/api/health-connect/` annehmen. Es kann nichts lesen, nichts exportieren und keine weiteren Tokens anlegen, genau wie `measurements:write`. Es erscheint in der Token-Tabelle der Einstellungen und ist dort widerrufbar. Laufzeit 365 Tage, bei jeder Übertragung im letzten Monat vor Ablauf verlängert, damit ein Handy in der Schublade nicht stirbt, ein verlorenes aber auch nicht ewig gilt. Der PKCE-Weg der iOS-App (`/api/auth/native/*`) wäre die Alternative; er bräuchte eine zweite Rücksprungadresse und bringt der App ein Vollzugriffs-Token, das sie nicht braucht.

### Zustand

`GET /api/health-connect/state` liefert, was der Server von diesem Gerät will und weiß:

```json
{
  "serverNow": "2026-11-28T09:00:00Z",
  "timezone": "Europe/Berlin",
  "minAppVersion": "1.0.0",
  "wantedTypes": ["WeightRecord", "BloodPressureRecord", "HeartRateRecord", "SleepSessionRecord"],
  "backfill": { "defaultDays": 30, "historyDays": 3650, "heartRateDays": 90 },
  "skipPackages": ["com.withings.wiscale2"],
  "lastAcceptedAt": "2026-11-28T08:02:11Z"
}
```

`wantedTypes` erlaubt dem Server, Typen ab- oder zuzuschalten, ohne App-Update, solange die App die Berechtigung hat. `skipPackages` kommt aus derselben Liste wie beim Import und spart Übertragung, der Server filtert trotzdem selbst.

### Übertragen

`POST /api/health-connect/batch`, Bearer mit `health-connect:write`, `Idempotency-Key` Pflicht, bis 500 Einträge und 4 MB wie beim Apple-Eingang.

```json
{
  "installId": "6f1c…",
  "trigger": "periodic",
  "records": [
    {
      "type": "WeightRecord",
      "id": "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c",
      "dataOrigin": "com.withings.wiscale2",
      "lastModifiedTime": "2026-11-28T06:41:03Z",
      "device": { "type": "scale", "manufacturer": "Withings", "model": "Body+" },
      "time": "2026-11-28T06:40:00Z",
      "zoneOffsetSeconds": 3600,
      "fields": { "weightGrams": 82350 }
    },
    {
      "type": "BloodPressureRecord",
      "id": "…",
      "dataOrigin": "com.omronhealthcare.omronconnect",
      "time": "2026-11-28T07:02:00Z",
      "zoneOffsetSeconds": 3600,
      "fields": { "systolicMmHg": 128, "diastolicMmHg": 82, "bodyPosition": 1, "measurementLocation": 3 }
    },
    {
      "type": "SleepSessionRecord",
      "id": "…",
      "dataOrigin": "com.sec.android.app.shealth",
      "startTime": "2026-11-27T22:31:00Z",
      "endTime": "2026-11-28T05:58:00Z",
      "startZoneOffsetSeconds": 3600,
      "fields": { "stages": [ { "start": "2026-11-27T22:31:00Z", "end": "2026-11-27T23:05:00Z", "stage": 4 } ] }
    }
  ],
  "dailyTotals": [
    { "type": "steps", "date": "2026-11-27", "value": 9412 },
    { "type": "activeCaloriesKcal", "date": "2026-11-27", "value": 512.4 }
  ],
  "deletions": ["5d2c…", "a91e…"]
}
```

`fields` trägt die Werte in den Einheiten und mit den Namen, die der Export-Mapper ohnehin kennt (Gramm, mmHg, mmol/L, Celsius, Codes für Haltung, Messort, Mahlzeitbezug, Schlafphase und Sportart wie in Health Connect). Der Server bildet daraus Zeilen mit `source = HEALTH_CONNECT` und den bekannten IDs `hc:<uuid>`, `hc:<uuid>:<n>` und `stats:…`. Trainings werden im selben Aufruf zu Workout-Zeilen. Für die Zuordnung wird der Kern von `mapper.ts` so herausgelöst, dass Import-Worker und neuer Eingang dieselbe Funktion rufen; heute liest der Importer aus SQLite-Zeilen, künftig aus einer gemeinsamen Zwischenform.

Die Antwort ist je Eintrag ein Ergebnis, damit die App weiß, ob sie ihr Token weiterschieben darf:

```json
{
  "results": [ { "id": "0b7f…", "status": "inserted" }, { "id": "…", "status": "skipped", "reason": "skip_package" } ],
  "dailyTotals": { "updated": 2 },
  "deletions": { "deleted": 1, "unknown": 1 },
  "next": { "stateVersion": 7 }
}
```

`status` ist einer von `inserted`, `updated`, `duplicate`, `skipped` (mit Grund: übersprungene App, Typ nicht gewünscht, gleiche Messung aus anderer Quelle) und `rejected` (mit Grund, nur bei kaputten Daten). `rejected` hält das Token nicht auf, damit ein einzelner kaputter Record nicht den Sync für immer blockiert.

Löschungen treffen nur Zeilen mit `source = HEALTH_CONNECT`, deren ID `hc:<uuid>` lautet oder mit `hc:<uuid>:` beginnt, weich wie bei iOS, sichtbar im Delta-Feed. Eine in HealthLog gelöschte Zeile bleibt gelöscht, auch wenn derselbe Record wieder ankommt; das ist schon die Regel des Importers.

### Sichtbarkeit

Jeder angenommene Batch aktualisiert eine Verbindung `health-connect-app` in `GET /api/integrations/status`, genauso wie `health-connect-remote`: letzter Kontakt, letzte angenommene Daten, App-Version, Gerätemodell. Der vorhandene Wächter (`watchdog.ts`) meldet dann „seit drei Tagen keine Daten vom Android-Gerät“, wie bei den anderen Quellen. Die iOS-App braucht dafür nur ein Symbol und einen Namen in `IntegrationOverviewPresentation`.

### Was fehlt, zusammengefasst

Ein Scope `health-connect:write` und die Koppelroute mit Einmalcode; die Routen `state`, `batch` und `pair`; ein aus dem Importer herausgelöster Mapper, der einzelne Records annimmt; die Löschregel für `hc:`-IDs; die Verbindung `health-connect-app` in Übersicht und Wächter; Doku in `docs/integrations/health-connect.md`; die OpenAPI-Einträge. Neue Datenbanktabellen braucht es höchstens eine kleine für die Koppelcodes und den Gerätezustand; die Messwerte landen in den vorhandenen.

## Play-Store-Weg

Zuerst klären, welches Entwicklerkonto es wird. Ein persönliches Konto aus der Zeit nach November 2023 bedeutet zwölf Tester über 14 Tage im geschlossenen Test, ein Organisationskonto eine D-U-N-S-Nummer. Beides kostet vor allem Kalenderzeit.

Dann die Unterlagen, die ohnehin sorgfältig sein müssen: eine Datenschutzerklärung auf einer festen Adresse (etwa auf healthlog.dev), die sagt, dass die App Daten nur an den vom Nutzer eingetragenen Server schickt, dass der Entwickler nichts empfängt und dass die Übertragung per TLS läuft; das Data-Safety-Formular; die Health apps declaration mit einer Begründung je Datentyp, die sich auf eine sichtbare Funktion bezieht (der Typ erscheint in HealthLog als Verlauf und im Arztbericht). Die Hintergrundberechtigung begründet sich mit dem einzigen Zweck der App: neue Werte ohne Öffnen der App an den eigenen Server übertragen. Die Verlaufsberechtigung mit dem einmaligen Übernehmen der Vorgeschichte. Für die Prüfer ein Testkonto auf einem Server, der schreiben darf, und eine kurze Anleitung zum Koppeln.

Ich würde mit wenigen Typen starten (Gewicht, Blutdruck, Puls, Ruhepuls, HRV, SpO2, Schlaf, Schritte, Training, Blutzucker) und weitere erst nachreichen, wenn die erste Freigabe steht. Jede neue Gruppe heißt eine neue Erklärung, aber eine kleinere Erstprüfung ist die sicherere.

Parallel ein signiertes APK in GitHub Releases. Signiert Play die App mit einem eigenen Schlüssel von Google, lassen sich Play-Installation und GitHub-APK nicht ineinander aktualisieren; das muss dann auf der Download-Seite stehen. Mit unserem Schlüssel bei Play ginge es. Die Wahl steht noch aus und ist nach dem ersten offenen Test endgültig.

## Aufwand

Grob geschätzt, in Arbeitstagen einer konzentrierten Umsetzung:

Die Server-Seite braucht etwa fünf bis acht Tage. Das meiste ist das Herauslösen des Mappers, ohne den Export-Import zu verändern (dessen Tests sind das Netz), dazu die drei Routen, der Scope, die Koppelung, die Übersicht und Integrationstests gegen echte Records.

Die App braucht etwa acht bis zwölf Tage für die erste Version: Gerüst und Build, Koppeln, Berechtigungsfluss mit allen Sonderfällen, Worker mit Änderungsprotokoll, Erstimport und Token-Verfall, die Abbildung von etwa zehn Record-Typen auf die Übertragungsform, Status und Fehler, Tests mit der Testbibliothek `connect-testing` und eine Probe auf zwei echten Geräten (ein Pixel, ein Samsung).

Der Play-Weg kostet ein bis zwei Tage Arbeit, aber drei bis sechs Wochen Kalenderzeit, je nach Konto und Prüfungsdauer.

Die laufende Pflege schätze ich auf einen Tag im Monat im Mittel: jährliches Anheben von `targetSdk` und `compileSdk`, SDK-Updates (Health Connect entwickelt sich schnell, Teile sind noch Alpha), gelegentlich eine erneute Play-Erklärung, Antworten auf Geräteprobleme. Weil die Abbildung auf dem Server liegt, landen inhaltliche Änderungen fast nie in der App. Gebaut und getestet wird in GitHub Actions auf `ubuntu-latest`; lokal reichen JDK 17 und das Android-SDK.

## Risiken

Die Zuverlässigkeit im Hintergrund ist das größte Risiko, nicht die Technik. Eine App, die man nie öffnet, sinkt in den Standby-Buckets, und manche Hersteller beenden Hintergrundarbeit sehr aggressiv. Gegenmittel: Bitte um Akku-Ausnahme, Lauf beim Laden, Wächter auf dem Server, der nach drei Tagen Stille Bescheid gibt, und ein Lauf bei jedem Öffnen der App.

Die Play-Prüfung kann ablehnen oder Nachfragen stellen, besonders wegen der Hintergrund- und Verlaufsberechtigung und wegen der „headless“-Regel. Gegenmittel: sichtbare Oberfläche, wenige Typen, sehr konkrete Begründungen, das Vorbild „Health Connect to Webhook“.

Die Annahme, dass die Record-ID aus dem Export und `metadata.id` über die API gleich sind, ist plausibel, aber unbewiesen. Stimmt sie nicht, entstehen Dubletten zwischen Export und Live-Sync. Das ist die erste Sache, die eine Probe prüfen muss; sonst braucht der Server eine Zuordnung über Zeit, Typ und Wert, wie sie der Importer als Sicherheitsnetz schon hat.

Health Connect ändert sich: neue Pflichtfelder, umbenannte Herkünfte (seit Juni 2026 tragen Handy-Schritte eine gerätespezifische Kennung statt `android`), Alpha-APIs. Weil die App nur weiterreicht, trifft das meist den Server.

Die Entwickler-Verifizierung und Googles Sideload-Politik können sich weiter verschieben. Mit einer Play-Veröffentlichung unter verifizierter Identität ist man davon am wenigsten abhängig.

Datenschutz: Die App hält ein Token, das schreiben darf, und liest Gesundheitsdaten. Das Token gehört in den Android-Keystore, Netzverkehr nur über HTTPS (Ausnahme nur für eine Adresse im Heimnetz, die der Nutzer ausdrücklich erlaubt), keine Gesundheitswerte in Logs.

## Offene Fragen an Marc

Ist Android 14 als Untergrenze in Ordnung? Das hält die App einfach und schließt einen kleiner werdenden Teil älterer Geräte aus.

Welches Play-Entwicklerkonto gibt es schon, persönlich oder als Organisation, und seit wann? Davon hängt ab, ob der Zwölf-Tester-Test nötig ist und wer die zwölf sind.

Gibt es ein Android-Testgerät, oder soll eines beschafft werden? Für die Probe der Hintergrundläufe reicht der Emulator nicht, mindestens ein Samsung sollte dabei sein, weil Samsung Health die häufigste Quelle sein wird.

Soll der Erstimport mit Verlaufsberechtigung die ganze Vorgeschichte holen, oder reicht für Altdaten der vorhandene Export-Upload, und die App beginnt bei 30 Tagen? Ohne Verlaufsberechtigung wird die Play-Prüfung einfacher.

Name und Paket: „HealthLog Sync“ mit `dev.healthlog.sync` oder ähnlich? Der Paketname ist nach der ersten Veröffentlichung nicht mehr änderbar.

Soll das Repo öffentlich sein wie der Server? Für F-Droid und für das Vertrauen in eine App mit Gesundheitsdaten wäre das gut, und es kostet nichts.

Wo läuft die Prüfer-Instanz für Google? Der Demo-Server im Nur-Lese-Modus taugt nicht; ein eigenes Prüfkonto auf einer beschreibbaren Instanz schon.


## Entscheidungen von Marc (28.11.2026)

Das Repo wird öffentlich, unter derselben Lizenz wie der Server. Android 14 ist als Untergrenze in Ordnung. (Am 30.11.2026 auf Android 9 gesenkt, siehe „Rahmen“ unter Architektur: derselbe Code, dazu der Weg in den Play Store und die Sperre ohne Hintergrund- und Verlaufslesen.) Die App soll alle Daten lesen, die Health Connect hergibt, so umfassend wie der HealthKit-Abgleich unter iOS, und dabei die gesamte Vorgeschichte holen, nicht nur 30 Tage. Wo es geht, nutzt sie die vorhandenen Server-Endpunkte und den Health-Connect-Mapper aus 1.42, statt etwas Paralleles zu bauen; wichtig ist ein verlässlicher, sparsamer Lauf im Hintergrund. Ein Android-Testgerät gibt es nicht, getestet wird zuerst im Emulator mit Testdaten, echtes Geräteverhalten kommt von Beta-Testern. Für den Paketnamen gibt es noch keinen Wunsch; vorgeschlagen ist `dev.healthlog.sync`, passend zum iOS-Präfix, und er muss vor der ersten Veröffentlichung bestätigt werden.


**Nachtrag 28.11. (Marc):** Lizenz der App wie das Push-Relay, also Apache-2.0 (frei weiterverwendbar). Der Server bleibt PolyForm Noncommercial.


## Nachtrag 28.11.: Abgleich mit anderen Android-Apps

Verglichen wurden die Manifeste von [Health Connect to Webhook](https://raw.githubusercontent.com/mcnaveen/health-connect-webhook/main/app/src/main/AndroidManifest.xml), [Life Dashboard Companion](https://f-droid.org/packages/com.owen282000.lifedashboard/) und [OpenVitals](https://codeberg.org/OpenVitals/android-app/raw/branch/main/app/src/main/AndroidManifest.xml), dazu Googles Doku. Health Sync, Exist, Bearable, Cronometer, Withings, Oura und Garmin legen ihr Manifest und ihr Hintergrundverhalten nicht offen; dazu gibt es nichts Belastbares.

Alle drei fordern neben den `READ_*`-Typen `READ_HEALTH_DATA_IN_BACKGROUND`, `READ_HEALTH_DATA_HISTORY` und `POST_NOTIFICATIONS` an, alle haben den Pflicht-Alias für `VIEW_PERMISSION_USAGE`. Unsere App hatte bis auf `POST_NOTIFICATIONS` schon alles; das ist jetzt ergänzt, für genau eine Meldung je Problem, das nur der Nutzer lösen kann (Token widerrufen, Berechtigung entzogen, Hintergrund-Lesen aus, Health Connect veraltet, App zu alt, Handy aus einer Sicherung).

`RECEIVE_BOOT_COMPLETED`, `ACCESS_NETWORK_STATE` und `WAKE_LOCK` bringt WorkManager über sein eigenes Manifest mit, samt `RescheduleReceiver` für den Neustart ([Quelle](https://raw.githubusercontent.com/androidx/androidx/androidx-main/work/work-runtime/src/main/AndroidManifest.xml)). Ein eigener Boot-Empfänger ist deshalb unnötig. Nach einem App-Update bleiben die Jobs erhalten; zur Sicherheit plant die App die periodische Arbeit bei jedem Öffnen und nach jedem Update (`MY_PACKAGE_REPLACED`) mit `ExistingPeriodicWorkPolicy.UPDATE` neu ein, das ändert an einem bestehenden Plan nichts außer der Spezifikation. Nicht bei jedem Start des Prozesses: Den startet auch der stündliche Lauf selbst, und ein `UPDATE`, das vor seinem Beginn ankommt, nimmt ihn wieder vom Plan.

Für den langen Erstimport nutzt die App einen Foreground-Service vom Typ `dataSync` über WorkManagers `setForeground`, wenn der Nutzer den Lauf angestoßen hat, die App offen ist oder die Akku-Ausnahme da ist: Ohne sie darf eine App seit Android 12 aus dem Hintergrund keinen Foreground-Service starten ([Ausnahmen](https://developer.android.com/develop/background-work/services/fgs/restrictions-bg-start)), und seit Android 15 hat `dataSync` sechs Stunden je Tag ([Android 15](https://developer.android.com/about/versions/15/behavior-changes-15)). Der Typ `health` ist für Trainings-Tracker gedacht und verlangt Sensor- oder Aktivitätsberechtigungen, die wir nicht brauchen ([FGS-Typen](https://developer.android.com/develop/background-work/services/fgs/service-types)). Google empfiehlt den Foreground-Service selbst für Lesevorgänge im Vordergrund, die in den Hintergrund geraten könnten ([Read data](https://developer.android.com/health-and-fitness/health-connect/read-data)). Im Play Console muss der Typ unter „App-Inhalte“ erklärt werden.

`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS` steht nur in der Build-Variante `github` (`app/src/github/AndroidManifest.xml`): Play lässt die direkte Bitte um Akku-Ausnahme für periodischen Abgleich nicht zu ([Doze](https://developer.android.com/training/monitoring-device-state/doze-standby)), eine spätere Play-Variante bekommt weder das Recht noch den Dialog. Bewusst nicht angefordert: `SCHEDULE_EXACT_ALARM` und `ACTIVITY_RECOGNITION`. Ohne den Dialog öffnet die App die Liste der Akku-Ausnahmen, zeigt an, ob sie schon ausgenommen ist, und verlinkt die Herstellerseite auf [dontkillmyapp.com](https://dontkillmyapp.com/samsung). Bei Samsung und Xiaomi muss der Nutzer selbst Hand anlegen („Apps, die nie im Standby sind“, Autostart), das kann keine App für ihn tun.

Fallen aus der Doku: Google nennt für die Ratenbegrenzung keine Zahlen, nur dass sie im Hintergrund strenger ist ([Rate limiting](https://developer.android.com/health-and-fitness/health-connect/rate-limiting)); der Client meldet sie als `IllegalStateException`, ältere Versionen als `RemoteException` mit „quota“ im Text. Ein `pageToken` kann leer statt `null` kommen. Ein entzogenes Recht wirft `SecurityException`; der Lauf hält dann an, der gespeicherte Stand bleibt, und der nächste Lauf liest, was noch erlaubt ist. Prioritäten zwischen Quellen kennt nur `aggregate()`, Rohdaten kommen aus allen Quellen, weshalb Summentypen als Tagessummen gehen.

Für die Play-Prüfung ist ein Satz aus der [Health-Connect-Richtlinie](https://support.google.com/googleplay/android-developer/answer/12991134) heikel: Apps, die „Daten zwischen inkompatiblen Geräten oder Plattformen synchronisieren“, sind ausgeschlossen. Die Begründung muss deshalb den Zweck nennen (eine persönliche Gesundheitsakte auf dem eigenen Server, mit Verlauf und Arztbericht), nicht den Transport.

## Nachtrag 28.11.: Lehren aus der iOS-App

Die iOS-App gleicht HealthKit schon lange ab; mehrere ihrer Fehler wären auf Android genauso passiert. Übernommen ist, was sich ohne neue Server-Arbeit übertragen lässt.

**Ein Token rückt erst nach der Bestätigung des Servers weiter, und eine 200 allein ist keine.** iOS schiebt einen Anker nur weiter, wenn jede Zeile eine endgültige Antwort hat. Die Android-App speicherte das neue Token schon bisher erst nach einem 2xx; jetzt hält sie es zusätzlich zurück, wenn die Antwort einen Status enthält, den sie nicht kennt.

**Ein kaputter Datensatz darf den Abgleich nicht für immer blockieren.** Auf iOS gingen über einen Monat Messwerte unbemerkt verloren, an anderer Stelle hing ein Typ in einer 422-Schleife. Die Android-App teilt ein Paket, das der Server als fehlerhaft ablehnt (413, 422), so lange, bis der schuldige Datensatz allein ist, und überspringt nur ihn. Damit aus einem Server-Fehler kein stiller Datenverlust wird, gilt das erst, nachdem der Server im selben Lauf schon etwas angenommen hat, und höchstens für 50 Datensätze je Lauf. Die Zahl steht im Status.

**Daten eines Kontos gehen nie unter einem anderen raus.** iOS bindet jeden Lauf an Konto und Token und prüft vor jedem Senden, ob beides noch gilt. Auf Android bekommt jede Kopplung eine eigene Kennung, der Sync-Stand liegt unter dieser Kennung, und vor jedem Paket prüft der Lauf, ob die Kopplung noch dieselbe ist. Ein Lauf, der ein Trennen oder Neukoppeln überlebt, schreibt nur noch in seinen alten, toten Bereich. Neu koppeln bricht laufende Arbeit ab, Trennen räumt Token, Schlüssel und allen Sync-Stand.

**Sicherungen bringen Zustände mit, aber keine Schlüssel.** Die Lehre aus einem Gerätewechsel dieser Woche: Eine Sicherung brachte auf dem neuen iPhone den Zustand „an“ mit, den zugehörigen Schlüssel aus dem Schlüsselbund nicht, und die App tat so, als sei alles eingerichtet. Die Android-App schließt ihre Daten per `allowBackup="false"` und `dataExtractionRules` von Sicherung und Geräteübertragung aus; das ist geprüft und bleibt so, denn ab Android 12 gilt `allowBackup="false"` nicht mehr für die Übertragung von Gerät zu Gerät, die Regeln schon. Weil Hersteller-Werkzeuge sich nicht immer daran halten, prüft die App zusätzlich bei jedem Start und jedem Lauf, ob der Keystore-Schlüssel zum gespeicherten Token noch da ist. Fehlt er sicher, verwirft sie die Kopplung und bittet um eine neue, statt verbunden auszusehen und nie zu senden. Kann der Keystore gerade nicht antworten, entscheidet sie nichts.

**Entdoppeln über stabile IDs.** Wie auf iOS mit `HKSample.uuid` dient auf Android `metadata.id` als Schlüssel (`hc:<uuid>` auf dem Server), Tagessummen sind über Typ und Datum eindeutig. Der `Idempotency-Key` ist ein Hash des Pakets, ein nach einem Absturz wiederholtes Paket trägt also denselben.

**Zeitzonen und Tagesgrenzen.** iOS schneidet Tagessummen in der Profilzone und gibt älteren Werten keine heutige Zone mit, damit Verlauf nicht verrutscht. Auf Android trägt jeder Record seinen eigenen Offset, und `aggregateGroupByPeriod` mit lokalen Zeiten rechnet jeden Record in seinem Offset; die Tage sind also die des Messorts. Offen bleibt der Fall, dass Gerätezone und Profilzone auseinanderliegen; auf iOS ist das eine bekannte Grenze an Umstellungstagen, hier entscheidet der Server, welcher Tag gilt.

**`Retry-After` ernst nehmen.** iOS wartet genau so lange, wie der Server sagt. Die Android-App liest den Kopf jetzt als Sekunden und als HTTP-Datum.

Nicht übernommen ist die Warteschlange für abgelehnte Zeilen, die iOS je Build erneut anbietet. Sie lohnt sich erst, wenn der Server sagt, welche Zeile warum fehlerhaft war; bis dahin reicht die Zahl im Status.

## Nachtrag 03.12.: Herkunft, Reihenfolge des Erstimports, lange Pulsserien

Aus dem ersten Bericht von einem echten Gerät (Android 13, Samsung Health als Quelle).

**Herkunft.** Jeder Record trägt neben Paket und Geräteklasse jetzt Hersteller und Modell des Geräts (`device`), wenn Health Connect sie kennt. Weil der Server Anfragen streng prüft, gehen die beiden Felder nur hinaus, wenn er in `GET /state` unter `capabilities` den Eintrag `record-origin` nennt. Tagessummen haben keine Herkunft, Health Connect mischt dort die Apps.

**Reihenfolge.** Der Erstimport lief Typ für Typ bis zum Anfang der Historie, alphabetisch; Puls kam als sechzehnter Typ dran, und die letzten Tage blieben stundenlang leer. Jetzt geht er reihum: je Durchgang ein Wochenfenster für jeden offenen Typ, die neueste Woche zuerst. Cursor, Seitentoken und Untergrenze je Typ sind dieselben wie vorher, ein abgebrochener Lauf setzt also genauso fort. Seit dem 24.12.2026 verdoppelt sich das Fenster eines Typs nach jedem, das auf eine Seite passte, bis höchstens ein Jahr (bei Trainings ein Monat, weil jedes zwei eigene Aufrufe kostet): Health Connect zählt Aufrufe und nicht Einträge, und ein Typ mit einem Eintrag im Monat kostete vorher einen Aufruf je Woche.

**Lange Pulsserien.** Ein `HeartRateRecord` mit mehr Werten, als ein Paket fasst (Sekundenpuls über anderthalb Stunden), wurde vom Server als zu groß abgelehnt und dann übersprungen. Er geht jetzt in Teilen mit derselben ID hinaus; der Server schlüsselt die Zeilen über ID und Zeitpunkt des Werts.

**Status.** Ein Fehler aus einem früheren Lauf verschwindet, sobald ein Lauf seine Prüfungen bestanden hat, nicht erst an dessen Ende. Ob gerade synchronisiert wird, liest die Oberfläche aus WorkManager, der Fortschritt des Erstimports rückt nach jedem Durchgang weiter.

**Änderungsprotokoll.** Ein verfallenes Token liest ohne Verlaufsberechtigung höchstens 30 Tage zurück, weil Health Connect weiter zurück nichts herausgibt. Ein langes Protokoll hält sich an das Zeitbudget des Laufs und wird im nächsten fortgesetzt.

**Verlauf später erlaubt.** Je Typ merkt sich die App, bis wohin sie ohne Verlaufsberechtigung gelesen hat. Ist die Berechtigung da, liest sie von dort weiter bis zum ältesten Record; das Änderungs-Token bleibt.

**Gelöschte Tage.** Eine Löschung nennt ihren Tag nicht, deshalb zählt die App danach 30 Tage neu, aber keinen vor dem Beginn des Verlaufs auf diesem Telefon: Den hat ein anderes gesendet. Hat ein Tag gar keine Daten mehr, sendet sie bei Wasser eine 0, und der Server räumt ihn. Bei den übrigen Summen wäre eine 0 eine Messung, dort bleibt die letzte Summe stehen, bis der Server eine Rücknahme kennt. Nie geleert werden Tage, die die App nicht lesen darf. Beim Grundumsatz gibt es keine leeren Tage: Health Connect rechnet ihn ab Android 14 auch ohne Record aus, notfalls für einen Durchschnittsmenschen. Er zählt deshalb erst ab seinem ersten Record.

**GPS-Routen.** Health Connect gibt die Route eines Trainings nur heraus, wenn die App offen ist und der Nutzer zugestimmt hat. Zurückgehaltene Routen stehen in einer Liste und gehen beim nächsten Lauf mit offener App hinaus. Das alles nur, wenn der Server in `GET /state` das Feld `storesRoutes: true` nennt. Bei `false`, und wenn das Feld fehlt, bleiben die Routen auf dem Telefon und in der Liste. Ein Server ohne das Feld verwirft sie bei ausgeschalteter Routenspeicherung still, und die Datenschutzerklärung verspricht, dass sie nur an einen Server gehen, der sie behält.

**Neue Typen.** Körperwasser, Knochenmasse, Achtsamkeit, Mahlzeiten mit Nährstoffen und Stockwerke als Tagessumme, jeweils nur, wenn der Server sie in seinem Zustand nennt.

## Nachtrag 23.12.: Freigabe, Play-Variante, Datenschutz

**Erst der Text, dann der Dialog.** Vor dem Dialog von Health Connect steht ein eigener Schirm: was gelesen wird, an welchen Server es geht, dass das auch bei geschlossener App passiert und dass der ganze Verlauf mitkommt. Google verlangt diesen Hinweis unmittelbar vor der Anfrage. Darunter wählt der Nutzer Gruppen; angeboten wird nur, was der Server in `GET /state` nennt. Die Zustimmung gilt je Kopplung: Vorher liest die App keine Gesundheitsdaten, auch wenn die Berechtigungen einer früheren Kopplung noch da sind. Eine Kopplung von vor diesem Stand, die schon gelesen hat, läuft weiter.

**Zyklus getrennt und aus.** Der Server nennt die Zyklustypen, sobald im Profil „weiblich“ steht. Dass er sie nennt, beweist also keinen Wunsch. Die Gruppe steht deshalb sichtbar für sich und ist bei jeder neuen Kopplung aus, bis sie jemand einschaltet, auch wenn die Berechtigungen einer früheren Kopplung noch da sind oder der Server die Typen erst später nennt. Eine Kopplung von vor diesem Stand behält, was dort erlaubt war. Eine ausgeschaltete Gruppe wird nicht gelesen, auch nicht für die Details eines Trainings, und nicht als fehlend gemeldet. Schaltet sie jemand während eines Laufs aus, endet der Lauf vor dem nächsten Paket.

**Trainings noch einmal lesen.** Die App merkt sich, aus welchen Typen sie die Details eines Trainings lesen durfte. Kommt einer dazu, etwa die Höhenmeter nach dem Update des Servers auf 1.51 oder der Puls nach dem Einschalten der Gruppe, liest sie den Verlauf der Trainings einmal neu. Der Server findet jedes Training an seiner ID und behält, was nicht mitkommt.

**Nur Typen mit Zweck.** Leistung, Geschwindigkeit, Gesamtenergie und die beiden Frequenzen sind aus Katalog und Manifest heraus, weil sie niemand las. Kommt eines davon später mit Zweck zurück, braucht es eine neue Freigabe durch den Nutzer und eine neue Erklärung bei Google.

**Zwei Varianten.** `github` ist die APK mit Bildschirmzeit und direktem Akku-Dialog, `play` das Bundle ohne beides. Die Unterschiede liegen in `src/github` und `src/play` unter denselben Namen. Begründungen je Berechtigung stehen in `play/permissions.md`, Store-Texte und Bilder in `fastlane/metadata/android`, die Datenschutzerklärung in `docs/privacy.md`; Tests vergleichen alle drei mit dem Code.

**Kein Lauf wartet auf einen anderen.** Bisher stand der stündliche Lauf hinter dem Erstimport an, und für Android lief er in dieser Zeit. Aufträge ab zehn Minuten zählt Android als Zeitüberschreitung, und nach mehr als zehn davon in 24 Stunden kommt die App in die strengste Stufe. Jetzt endet ein Lauf sofort, wenn schon einer arbeitet. Hat der Nutzer etwas geändert, holt der laufende es am Ende nach.

**Der Erstimport läuft in einem Stück.** Der Foreground-Service endete nach 45 Minuten, danach ging es bei geschlossener App in Schritten von sieben Minuten weiter. Jetzt behält der Lauf den Dienst, bis der Verlauf da ist. Alle 45 Minuten beginnt er eine neue Runde: Einstellungen, Berechtigungen und Serverzustand neu lesen, dann das Änderungsprotokoll, dann weiter im Verlauf. Eine frische Messung wartet also nicht länger als vorher. Stoppt Android den Dienst nach sechs Stunden, startet die App ihn 24 Stunden lang nicht von selbst, weil Android ihn dann ablehnt und WorkManager das nicht meldet; beim Öffnen der App beginnt Androids Zählung neu.

**Anhalten.** Die Benachrichtigung des Erstimports hat einen Knopf, der den Dienst beendet; Google verlangt das von jedem Foreground-Service. Der Stand ist je Seite gespeichert. Danach arbeitet nur noch der stündliche Lauf, je höchstens sieben Minuten und ohne Folgelauf. Was sonst noch wartet, fällt weg; eine geänderte Einstellung nimmt der stündliche Lauf mit. Der Dienst kommt erst wieder, wenn der Nutzer die App öffnet oder synchronisiert. Nach Androids Stopp nach sechs Stunden ist das anders: Den hat niemand gewünscht, also geht es in kurzen Schritten hintereinander weiter. WorkManagers eigener Abbruch-Knopf taugt dafür nicht: Träfe er den stündlichen Lauf, wäre dessen Plan mit weg.
