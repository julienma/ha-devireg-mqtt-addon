# Devismart MQTT (patched)

Basé sur [bob-tm/ha-apps](https://github.com/bob-tm/ha-apps) 0.5 et
[igor-podpalchenko/ha-devi-mqtt](https://github.com/igor-podpalchenko/ha-devi-mqtt), avec la liste
complète des serveurs du cloud Danfoss et une reconnexion fiabilisée (voir le CHANGELOG).

Les noms ci-dessous (`72ae8254_…`) supposent que le dépôt a été ajouté avec l'URL exacte
`https://github.com/julienma/ha-devireg-mqtt-addon`. En cas de doute, le vrai nom du conteneur
est donné par `docker ps --format '{{.Names}}' | grep devismart`.

## 1. Configuration

Onglet **Configuration** :

- **MQTT** : laisser l'utilisateur vide (et l'hôte à `core-mosquitto`) pour utiliser
  automatiquement le broker Mosquitto de HA et les identifiants qu'il fournit (`Using the MQTT broker provided by Home Assistant` dans le
  journal). Sinon renseigner hôte (`core-mosquitto` pour l'add-on Mosquitto), port, utilisateur
  et mot de passe.
- **Niveau de journalisation** : `debug` affiche chaque message publié sur MQTT.
- **Délai de rejeu des commandes** (10 min par défaut) : une commande envoyée depuis HA pendant
  qu'un thermostat est déconnecté lui est transmise à sa reconnexion si elle a moins de ce délai,
  sinon elle est abandonnée (`Command … dropped` dans le journal). `0` désactive le rejeu.
  C'est pourquoi le thermostat, les consignes, le mode et les interrupteurs restent disponibles
  dans HA quand leur thermostat est déconnecté (« Device connected » indique son état réel), alors
  que les capteurs passent indisponibles.

Au premier démarrage, le journal affiche `devi_config.json not found: waiting for the thermostats to
be paired` : l'add-on attend d'être appairé, et démarre tout seul une fois l'appairage terminé.

Si l'add-on Devismart MQTT d'origine est installé, l'arrêter : les deux publient sur les mêmes
topics MQTT.

## 2. Prérequis à l'appairage : tous les thermostats joignables

L'app ECtemp Smart **refuse de générer un code OTP tant qu'un seul thermostat de la maison est
injoignable**. Ouvrir l'app et attendre que tous les thermostats y soient affichés ; enchaîner
l'appairage tant que c'est le cas.

Avant d'appairer, supprimer dans l'app les accès partagés obsolètes : chaque thermostat n'a que
10 emplacements d'appairage.

## 3. Appairer

1. Installer l'add-on **Advanced SSH & Web Terminal**, désactiver son *Protection mode*,
   l'ouvrir.
2. Lancer l'appairage :
   ```bash
   docker exec -it app_72ae8254_devismart-mqtt /config.sh
   ```
3. Dans l'app : Réglages → Partager la maison, et saisir le code (avec ou sans les tirets). Le
   premier code échoue souvent : en régénérer un et recommencer (10 essais au plus). L'étape peut
   être longue.
4. L'identité du pont est enregistrée dans `devi_config.json` dès que l'app a envoyé la
   configuration de la maison. L'outil interroge ensuite chaque thermostat pour son numéro de série,
   3 minutes au plus. Si certains ne répondent pas, le fichier est enregistré sans eux : une fois
   qu'ils sont joignables dans l'app, les ajouter avec
   ```bash
   docker exec -it app_72ae8254_devismart-mqtt /config.sh --verify
   ```
   puis redémarrer l'add-on. Pas besoin de nouvel OTP.

`--verify` peut être relancé à tout moment : il vérifie que la clé correspond bien à l'identité
appairée et que chaque thermostat répond avec le numéro de série enregistré (le pont en cours
d'exécution, qui utilise la même identité, peut se reconnecter une fois pendant ce temps).
`devi_config.json` n'est lisible que par root ; la version précédente est conservée dans
`devi_config.json.bak`.

## 4. Sauvegarder l'identité — immédiatement

```bash
docker exec app_72ae8254_devismart-mqtt cat /config/devi_config.json
```

(Le dossier de configuration de l'add-on, `/config` dans le conteneur, est
`/mnt/data/supervisor/app_configs/72ae8254_devismart-mqtt/` sur l'hôte ; le terminal SSH ne le
monte pas, d'où le `docker exec`.)

Copier la sortie dans un gestionnaire de mots de passe. Elle contient la clé privée du pont : la
perdre oblige à ré-appairer, donc à réunir à nouveau tous les thermostats.

## 5. Vérifier

Dans le journal :

- `Starting Devismart MQTT 0.6.0-patched`, puis `Connected to broker …` et `Subscribed to devi/command/#` ;
- `Successfully connected to Danfoss grid` ;
- `Connection established` pour chaque thermostat ;
- en cas d'échec : `Reconnecting to peer … in N s`, N augmentant de 10 à 300 s.

Chaque thermostat apparaît comme un appareil de l'intégration MQTT, avec toutes ses entités
(découverte par appareil : un seul message par thermostat). Les entités créées par les versions
antérieures à 0.6.0 sont migrées au premier démarrage, en gardant leurs identifiants et leur
historique (`Migrating N entities to device-based discovery` dans le journal). Un thermostat peut mettre quelques minutes
à se connecter : certains ne restent joignables sur le cloud que par intermittence, l'add-on
réessaie jusqu'à tomber dans une fenêtre, puis la connexion tient.

## Personnalisation des entités

Les modèles d'auto-discovery peuvent être surchargés : copier le dossier
`auto-discovery-templates` dans le dossier de configuration de l'add-on (`/config` dans le
conteneur) et modifier les JSON :
```bash
docker exec app_72ae8254_devismart-mqtt cp -r /app/auto-discovery-templates /config/
```
Ils sont prioritaires sur ceux intégrés à l'add-on. Chaque fichier décrit une entité ; l'add-on
les regroupe en un message de découverte par thermostat.
