# Beeper Veille Android — v0.1.0

Petite application Android personnelle de veille Discord à partir de **Beeper Android**.

## Fonctions incluses

- accès local à Beeper via le Content Provider `com.beeper.api` ;
- affichage des salons `protocol=discord` ;
- recherche instantanée des salons par nom ;
- sélection de plusieurs salons ;
- périodes : depuis le dernier passage, aujourd'hui, hier, 7 jours, 30 jours ;
- mots-clés séparés par virgules avec option **2 messages de contexte avant/après** ;
- condensé local par jour et salon (volume, participants, extraits, occurrences) ;
- export du corpus retenu en **TXT UTF-8** avec le sélecteur de fichiers Android ;
- bouton **Résumer dans ChatGPT** : prépare une consigne de synthèse + le corpus et l'envoie à l'application ChatGPT si elle est installée, sinon au menu de partage Android ;
- mémorisation du dernier message traité par salon ;
- veille périodique 1 h / 6 h / 12 h / 24 h avec notification en cas de nouvelle activité (ou de mot-clé trouvé).

## Installation / autorisations

1. Installer Beeper Android et y connecter Discord.
2. Installer l'APK de Beeper Veille.
3. Au premier lancement, autoriser **la lecture Beeper**.
4. Pour la veille automatique, autoriser aussi les notifications si Android le demande.

L'application ne demande pas la permission d'envoyer des messages via Beeper.

## Utilisation

1. Rechercher un salon dans **Rechercher un salon Discord**.
2. Cocher un ou plusieurs salons.
3. Choisir la période.
4. Facultatif : saisir `mordheim, halfling, mirliton` par exemple.
5. Appuyer sur **Charger la veille**.
6. Lire le condensé local, exporter en TXT ou utiliser **Résumer dans ChatGPT**.

### Mode quotidien

Laisser le champ mots-clés vide. L'application retient tous les messages de la période choisie.

### Mode mot-clé

Saisir un ou plusieurs termes. L'application conserve les messages contenant ces termes et, si l'option est activée, deux messages avant et deux après afin de garder le contexte.

### Depuis le dernier passage

Chaque chargement mémorise le timestamp le plus récent lu pour chaque salon. Le prochain passage peut donc récupérer uniquement la suite.

## Remarques techniques

Beeper indique actuellement que son Content Provider Android est **expérimental**.

## Construire l'APK

Le dépôt contient un workflow GitHub Actions (`.github/workflows/build-apk.yml`).

- onglet **Actions** → **Build Android APK** → **Run workflow** ;
- récupérer l'artefact `BeeperVeille-debug-apk`.

On peut aussi ouvrir le projet dans Android Studio et lancer `assembleDebug`.


## APK signing

Installable releases must be signed with the project's private stable signing key.
The key is intentionally **not stored in this public repository**.

GitHub Actions builds an unsigned release APK. Before distribution, the APK must be
zip-aligned and signed with Android's `apksigner`, using APK Signature Scheme v2 or
newer in addition to v1 when needed for compatibility.

Do **not** distribute:
- randomly signed debug APKs: the signing certificate changes and Android rejects updates;
- APKs signed only with `jarsigner` / v1: apps targeting Android 11+ require v2 or higher.

Typical release flow:

```bash
zipalign -p -f 4 app-release-unsigned.apk app-release-aligned.apk
apksigner sign --ks BeeperVeille-signing.keystore \
  --v1-signing-enabled true --v2-signing-enabled true --v3-signing-enabled true \
  --out BeeperVeille-release.apk app-release-aligned.apk
apksigner verify --verbose --print-certs BeeperVeille-release.apk
```

Keep the keystore and its password private and backed up. Losing the signing key prevents
future in-place updates of installations signed with that key.


## Export source references

TXT and JSON exports retain Beeper identifiers for every exported message:

- Android Content Provider `roomId`
- Android Content Provider `originalId`
- `senderContactId` when available
- source/network identifiers extracted from a known conversation URL
- native conversation and message URLs when they can be reconstructed safely

The JSON schema is `beeper-veille.export.v1`.

Native permalink support is conservative:

- Discord: message permalink when a Discord conversation URL is configured and a message snowflake can be recovered.
- Telegram: public/private `t.me` permalink when a conversation URL is configured and `originalId` is a numeric Telegram message ID.
- Slack: permalink when a workspace channel URL is configured and `originalId` is a Slack timestamp.
- Matrix/Beeper rooms: `matrix.to` room/event permalink when `roomId` and `originalId` are Matrix identifiers.
- WhatsApp, Signal, Google Messages, and unknown networks: retain IDs and any manually configured conversation URL; do not invent per-message links.

Beeper Android's public Content Provider does not currently expose a portable chat/message deep-link.
Beeper Desktop exposes `POST http://localhost:23373/v1/focus` with `chatID` and optional
`messageID`; exports preserve Android IDs as unverified candidates rather than claiming they are
portable across Android and Desktop APIs.

The ChatGPT prompt explicitly asks the model to preserve source URLs as clickable links and to retain
Beeper identifiers for important messages when no permalink exists.
