# Devismart MQTT (patched) — dépôt d'add-on Home Assistant

Add-on Home Assistant pour les thermostats Danfoss **ECtemp Smart / DEVIreg Smart**, exposés dans
HA via MQTT. Version corrigée de [bob-tm/ha-apps](https://github.com/bob-tm/ha-apps) 0.5,
elle-même basée sur [igor-podpalchenko/ha-devi-mqtt](https://github.com/igor-podpalchenko/ha-devi-mqtt)
et [OpenSDG](https://github.com/Sonic-Amiga/opensdg-java).

## Ce qui change par rapport à l'original

- **Liste complète des serveurs du cloud Danfoss** (SecureDeviceGrid), rafraîchie par DNS à chaque connexion. opensdg n'en connaissait
  que 4 : les thermostats enregistrés sur les autres étaient injoignables
  (`Connection refused by grid: 1`).
- Thread dédié pour le keepalive du cloud.
- Une connexion au cloud en échec est jetée au lieu d'être réutilisée dans un état cassé.
- Reconnexion avec backoff exponentiel et gigue (10 s → 5 min) au lieu d'un retry fixe de 10 s.
- Toute erreur pendant la connexion déclenche une reconnexion, sans doublons.
- Connexion MQTT : reconnexion gérée par Paho, abonnement aux commandes renouvelé après chaque
  reconnexion, plus de boucle infinie `Client is connected (32100)`.
- Entités indisponibles quand le pont s'arrête, et capteurs aussi quand leur thermostat est
  déconnecté, au lieu d'afficher des valeurs figées ; les entités pilotables (thermostat, consignes,
  mode, interrupteurs) restent disponibles pour pouvoir les régler. Découverte et états republiés
  au redémarrage de HA et à la reconnexion MQTT.
- Commandes envoyées à un thermostat déconnecté rejouées à sa reconnexion (10 min max par défaut).
- Identifiants MQTT fournis par HA si aucun utilisateur n'est configuré.
- Redémarrage automatique du pont après une erreur fatale ; option de niveau de journalisation.
- Images préconstruites (GHCR) : plus de compilation sur la machine HA.
- Capteur « Sensor cloud connected » supprimé : certains thermostats l'envoient ON, OFF, OFF toutes
  les ~7 s alors que leurs données arrivent ; « Device connected » donne l'état réel.
- Cœur du pont réécrit sans openHAB : un fil d'exécution par thermostat, commandes rejouées dans
  l'ordre une fois le mode du thermostat connu, publication MQTT qui ne bloque jamais les
  thermostats, états retenus sur le broker, découverte par appareil.
- Image allégée : runtime Java réduit aux modules utilisés (`jlink`), service s6 et bashio.
- Le code Java corrigé est embarqué dans [`devismart-mqtt/bridge/`](devismart-mqtt/bridge/) : le
  build ne clone plus rien sur GitHub.

Détail dans le [CHANGELOG](devismart-mqtt/CHANGELOG.md).

## Installation

[![Ajouter le dépôt à Home Assistant](https://my.home-assistant.io/badges/supervisor_add_addon_repository.svg)](https://my.home-assistant.io/redirect/supervisor_add_addon_repository/?repository_url=https%3A%2F%2Fgithub.com%2Fjulienma%2Fha-devireg-mqtt-addon)

Ou à la main : **Paramètres → Modules complémentaires → Boutique → ⋮ → Dépôts**, ajouter
exactement :

```
https://github.com/julienma/ha-devireg-mqtt-addon
```

Sans `/` final ni `.git` : HA dérive le nom interne de l'add-on de cette URL. Avec celle-ci,
le conteneur s'appelle `app_72ae8254_devismart-mqtt` et sa configuration est dans
`/mnt/data/supervisor/app_configs/72ae8254_devismart-mqtt/` sur l'hôte (les noms utilisés dans la
documentation ; les versions de HA antérieures aux « apps » utilisaient le préfixe `addon_`).

Installer ensuite **Devismart MQTT (patched)**. L'image est préconstruite par GitHub Actions et
téléchargée depuis GHCR (`ghcr.io/julienma/{arch}-addon-devismart-mqtt`). Architectures :
`aarch64`, `amd64`.

⚠️ Si l'add-on Devismart MQTT d'origine est installé, l'arrêter (et désactiver son démarrage
automatique) : les deux publient sur les mêmes topics MQTT.

La configuration, l'appairage des thermostats et la sauvegarde de l'identité sont décrits
dans l'onglet **Documentation** de l'add-on ([DOCS.md](devismart-mqtt/DOCS.md)).

## Liste des serveurs du cloud

Les thermostats trouvent les serveurs du cloud en résolvant `mdg-danfoss.hosted.trifork.com`.
Le pont fait de même à chaque connexion au cloud, et fusionne la réponse avec une liste intégrée,
utilisée seule si le DNS échoue. Un serveur ajouté par Danfoss est donc pris en compte sans mise à
jour de l'add-on ; le journal l'indique (`… returned servers missing from the built-in list`).

Pour voir la liste actuelle :

```bash
dig +short mdg-danfoss.hosted.trifork.com
```

Liste intégrée, au 2026-11-29, dans
[`DanfossGrid.java`](devismart-mqtt/bridge/src/main/java/io/github/sonic_amiga/opensdg/java/DanfossGrid.java) :

```
77.66.11.90   77.66.11.92   77.66.7.41    77.66.7.42
5.179.92.171  5.179.92.172  5.179.92.180  5.179.92.182
```

Si le journal signale de nouveaux serveurs, les ajouter à `KNOWN_SERVERS` dans `DanfossGrid.java`
(pour qu'ils restent disponibles si le DNS tombe), incrémenter `version` dans
[`devismart-mqtt/config.yaml`](devismart-mqtt/config.yaml) et pousser.

## Publier une version

1. Incrémenter `version` dans [`devismart-mqtt/config.yaml`](devismart-mqtt/config.yaml) et
   compléter le [CHANGELOG](devismart-mqtt/CHANGELOG.md).
2. Pousser sur `main` (ou fusionner la PR) : le workflow **Images** lance les tests, puis
   construit et publie l'image de chaque architecture sur GHCR (seul `main` publie).
   Première publication uniquement : GHCR crée les paquets en privé, les passer en public
   (GitHub > Packages > `{arch}-addon-devismart-mqtt` > Package settings > Change visibility),
   sinon HA ne peut pas les télécharger.
3. Attendre la fin du workflow **Images** (quelques minutes) avant de mettre à jour l'add-on dans
   HA : HA voit la nouvelle version dès le push, mais ne peut pas télécharger une image pas encore
   publiée.

Une image publiée n'est jamais remplacée : toute modification passe par une nouvelle version.

Pour compiler et lancer les tests en local (Java 21 et Maven via [mise](https://mise.jdx.dev)) :

```bash
cd devismart-mqtt/bridge
mise exec java@temurin-21 maven@3 -- mvn verify
```
