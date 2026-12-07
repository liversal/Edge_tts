# Edge TTS MP3

Application Android légère qui transforme un texte en fichier MP3 avec le service Microsoft Edge TTS. Elle est conçue pour être pilotée sans interface, notamment depuis MacroDroid.

## Fonctionnement

1. MacroDroid envoie un Intent Broadcast à `TtsCommandReceiver`.
2. Le récepteur démarre `TtsForegroundService` en service de premier plan.
3. Le texte est découpé en blocs et les voix sont choisies automatiquement (ou imposées).
4. Les blocs audio sont assemblés en MP3 dans un fichier temporaire du même dossier.
5. Le fichier temporaire remplace le fichier cible, puis l'application diffuse un Intent de résultat.

La synthèse nécessite une connexion Internet.

## Compatibilité

- Android 8.0 (API 26) ou version ultérieure.
- Cible Android 14 (API 34).
- Java 17 / Gradle Wrapper du projet.

## MacroDroid : envoyer une demande

Créer une macro avec l'action **Envoyer un Intent** :

| Champ | Valeur |
|---|---|
| Type | Broadcast |
| Action | `com.liversal.edgettsmp3.ACTION_CONVERT` |
| Package | `com.liversal.edgettsmp3` |
| Classe | `com.liversal.edgettsmp3.TtsCommandReceiver` |
| Données | Laisser vide |
| Type MIME | Laisser vide |

Ajouter les extras suivants (tous de type String) :

| Nom | Obligatoire | Valeur |
|---|---:|---|
| `text` | Non* | Texte à prononcer directement, par exemple `{lv=mon_texte}` |
| `text_file` | Non* | Chemin absolu d'un fichier texte UTF-8 ou PDF à lire |
| `extracted_text_file` | Non | Chemin absolu du fichier `.txt` qui contiendra le texte extrait avant synthèse |
| `audio_file` | Non | Chemin absolu du MP3 de sortie |
| `voice` | Non | `auto` ou nom exact d'une voix Edge TTS |

Exemple de chemin de fichier source :

`/storage/emulated/0/Documents/mon_document.pdf`

L'extra `text_file` est prioritaire sur `text` lorsqu'il est présent et non vide. Il accepte un chemin absolu ou une URI locale `file://`. Les fichiers PDF sont extraits avec PDFBox ; les autres fichiers sont lus en UTF-8 et un BOM éventuel est retiré. Le texte PDF est normalisé en Unicode NFKC, notamment pour rendre les formes de présentation arabes compatibles avec la détection linguistique. Si `extracted_text_file` est fourni, le texte exact obtenu après extraction et normalisation est enregistré en UTF-8 à cet emplacement, avant le découpage linguistique et l'appel à Edge TTS. Le dossier parent est créé si nécessaire. Le chemin est renvoyé dans l'extra `extracted_text_file` du broadcast `ACTION_RESULT`, même si la synthèse échoue après l'enregistrement. Ce fichier ne doit pas être le même que le PDF source ou le MP3 de sortie.

*Il faut fournir au moins l'un des deux extras `text` ou `text_file`. Si les deux sont absents ou vides, ou si le fichier n'existe pas, est illisible, protégé par mot de passe ou ne contient aucun texte exploitable, le broadcast `ACTION_RESULT` renvoie `success=false`, `status=error` et un message explicatif dans `error`.

Exemple de chemin de sortie :

`/storage/emulated/0/Music/EdgeTTS/mon_audio.mp3`

Si `audio_file` est absent ou vide, le fichier est créé sous :

`Download/edge_tts.mp3`

Le dossier parent est créé si nécessaire. Un fichier de même nom est remplacé. Utiliser un chemin de fichier accessible en écriture par l'application ; un URI `content://` n'est pas un chemin de fichier valide pour ce paramètre.

## MacroDroid : recevoir le résultat

Créer une seconde macro avec le déclencheur **Intent reçu** et l'action :

`com.liversal.edgettsmp3.ACTION_RESULT`

Le broadcast de résultat contient :

| Extra | Type | Signification |
|---|---|---|
| `success` | Boolean | `true` si le MP3 a été écrit, sinon `false` |
| `status` | String | `success` ou `error` |
| `audio_file` | String | Chemin du MP3 en cas de succès, chaîne vide en cas d'échec |
| `error` | String | Message d'erreur en cas d'échec, chaîne vide en cas de succès |
| `extracted_text_file` | String | Chemin du texte extrait enregistré, ou chaîne vide si aucun chemin n'a été demandé |

Dans MacroDroid, enregistrer l'extra `audio_file` dans une variable chaîne lorsque `status` vaut `success`. En cas d'erreur, enregistrer `error` et consulter son contenu. Le traitement est asynchrone : attendre le broadcast de résultat plutôt que supposer que le fichier existe immédiatement après l'envoi de la demande.

## Voix

La valeur `auto` (valeur par défaut) active la détection automatique de langue. Les voix actuellement définies dans le découpage linguistique incluent :

- Français : `fr-FR-HenriNeural`
- Anglais : `en-US-ChristopherNeural`
- Arabe marocain : `ar-MA-JamalNeural`

Une voix explicite peut être fournie dans l'extra `voice`.

## Écriture des MP3 et stockage Android

Le MP3 est d'abord écrit dans un fichier temporaire situé dans le dossier de destination. Les données sont vidées avec `flush()`. L'appel `FileDescriptor.sync()` est tenté, mais une `SyncFailedException` est tolérée : certains systèmes de fichiers FUSE du stockage partagé Android refusent cette synchronisation explicite.

Le flux est fermé avant le remplacement de la cible. L'application tente de supprimer le fichier cible existant puis de renommer le fichier temporaire. Si le renommage échoue, elle copie le temporaire sur la cible avec remplacement, puis supprime le temporaire.

Sur Android 11 et versions ultérieures, l'accès au stockage partagé dépend des autorisations accordées à l'application et des restrictions Android applicables. Autoriser l'accès aux fichiers demandé par l'application et choisir un dossier accessible.

## Compilation et tests

Avec le JDK 17 :

```bash
./gradlew testDebugUnitTest
./gradlew assembleDebug
./gradlew assembleRelease
```

Le workflow GitHub Actions `.github/workflows/build.yml` exécute les tests unitaires avant de construire l'APK Release signé. La signature utilise les secrets GitHub configurés pour le dépôt.

## Intents : contrat stable

Les identifiants de l'action de conversion, de l'action de résultat et des extras décrits ci-dessus constituent le contrat d'intégration MacroDroid. La correction du mécanisme d'écriture MP3 ne change pas ce contrat.
