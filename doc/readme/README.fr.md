[English](../../README.md) · [简体中文](README.zh.md) · Français · [Bahasa Indonesia](README.id.md) · [日本語](README.ja.md) · [한국어](README.ko.md)

<p align="center">
  <img src="../icon/zerotermux-next-icon.svg" width="72" alt="ZeroTermux-Next">
</p>

<h1 align="center">ZeroTermux-Next</h1>

<p align="center">
  <strong>Une nouvelle expérience de terminal, conçue à partir de zéro.</strong><br>
  Gestionnaire d'environnements Linux pour Android, repensé à partir de ZeroTermux.
</p>

<p align="center">
  Android 8.0+ · arm64-v8a · GPL-3.0
</p>

## Fonctionnalités

- **Distributions et Termux compatible** : téléchargez des distributions Linux ou activez Termux compatible avec les dépôts officiels.
- **Plusieurs moteurs d'exécution** : basculez un même rootfs entre PRoot, chroot-ng et ruri chroot, avec des profils d'exécution réutilisables.
- **Local et SSH réunis** : gérez les environnements locaux et les hôtes SSH depuis l'accueil, avec multisessions, composition IME, clavier physique et reconnexion automatique.
- **Sauvegarde et synchronisation chiffrée** : importez et exportez les environnements indépendamment, accédez au dossier personnel via le sélecteur système et synchronisez la configuration ainsi que les clés SSH chiffrées en AES-GCM via WebDAV, Cloudflare Workers ou SFTP.
- **Extensions et assistant IA** : ajoutez par extensions des palettes de couleurs, touches supplémentaires, panneaux, actions de terminal, entrées sur l'accueil et le lanceur, et tâches en arrière-plan ; les dépendances s'installent automatiquement et les identifiants des extensions sont chiffrés sur l'appareil. L'assistant IA du terminal mène des conversations suivies via des API compatibles OpenAI ou Anthropic.
- **Accès à distance et MCP** : gérez environnements, sessions et réglages depuis un navigateur appairé sur le même réseau local, et laissez d'autres clients IA se connecter via MCP. Des modèles d'autorisations limitent ce que chacun peut faire, et les commandes attendent une confirmation sur le téléphone.
- **Interface multilingue** : chinois simplifié, anglais, français, indonésien, japonais et coréen.

## Installation et prérequis

En cours de développement, aucune version officielle n'est encore publiée.

- **Android** : 8.0 (API 26) ou supérieur
- **Architectures** : `arm64-v8a`
- **PRoot (par défaut)** : sans root, compatibilité maximale
- **chroot-ng (expérimental)** : sans root, `arm64-v8a` uniquement, nécessite la prise en charge du système ; les opérations sur les fichiers sont 2 à 5 fois plus rapides qu'avec PRoot ([mesures](../runtime.en.md#performance-of-chroot-ng-and-proot))
- **chroot (ruri)** : nécessite root, demandé uniquement lors de la sélection ou du démarrage

## Migration depuis ZeroTermux

- Importez les sauvegardes d'origine `.tar.gz`, `.tar.bz2`, `.tar.xz` ainsi que les archives rootfs standard.
- Les distributions intégrées dans une sauvegarde d'origine sont séparées en environnements distincts par défaut, l'environnement Termux restant facultatif.
- Les environnements Termux exportés conservent la structure d'origine et peuvent être restaurés dans ZeroTermux.

## Compilation depuis les sources

Nécessite JDK 17, Python 3, make et Android SDK (avec CMake et la version de NDK définie). Voir le [guide de développement](../development.en.md).

```bash
python3 tools/upstream.py prepare
./gradlew :app:assembleDebug
```

## Documentation

- [Conception](../design.en.md) : positionnement produit, règles d'interface et rédaction
- [Architecture](../ARCHITECTURE.en.md) : structure des dossiers, couches et contraintes
- [Cœur d'exécution](../runtime.en.md) : moteurs, formats de sauvegarde, synchronisation et catalogues
- [Extensions](../plugins.en.md) : structure de paquet, points d'extension et protocole de scripts
- [Développement](../development.en.md) : compilation locale, outils de débogage et vérification
- [Sources amont](../upstreams.en.md) : origines, versions et licences des dépendances

## Contribuer

- **Anomalies et code** : voir [CONTRIBUTING.en.md](../../CONTRIBUTING.en.md). Les fonctionnalités réalisables via les points d'extension doivent être développées comme extensions.
- **Traductions** : aucune compétence en code requise. Modifiez le tableau CSV dans `translations/` ; voir [Translations](../../CONTRIBUTING.en.md#translations).
- **Outils d'IA** : faites lire [AGENTS.md](../../AGENTS.md) à l'outil avant de commencer.

## Licence et remerciements

Publié sous licence [GPL-3.0](../../LICENSE).

Basé sur Termux, ZeroTermux, PRoot, chroot-ng, ruri et d'autres projets open source. Voir [Sources amont](../upstreams.en.md) et [Sources des ressources](../development.en.md#material-sources).
