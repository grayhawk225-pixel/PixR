# PixR

Application Android d'amélioration et d'agrandissement de photos **fidèle** : 100 % local, hors-ligne. Le moteur classique est **0 % génératif** : chaque pixel de sortie provient d'échantillons réels de l'image ou de la rafale.

Un mode optionnel, **Amélioration par IA (SwinIR ×4)**, disponible dans l'Atelier, agrandit par réseau de neurones, toujours sur l'appareil. Ce mode estime des pixels qui ne viennent pas de la prise de vue : il est présenté à part, jamais activé par défaut, et son résultat est rejeté si l'image s'écarte de la source de plus de 1 %. Le modèle (`app/src/main/assets/swinir_x4_t128_int8.onnx`, non versionné) doit être ajouté avant la compilation ; ses poids sont entraînés sur DIV2K (usage académique) : **vérifier la licence avant toute diffusion commerciale**.

## Fonctionnalités

- **Labo (cœur de l'application)** : toutes les photos y arrivent et y sont traitées, avec progression, Avant / Après et reprise après interruption.
  - *Améliorer* : chaque photo est analysée (bruit, blocs JPEG, photo terne, texte) puis traitée automatiquement : réduction du bruit et des blocs, netteté, éclaircissement des ombres, tassement des hautes lumières, clarté (contraste local) et balance des blancs. Trois **intensités** : Léger, Normal (par défaut), Fort. Le Labo indique la part de pixels réellement modifiés, et signale une photo déjà très bonne. Un **garde-fou de fidélité** borne toute modification locale à 3 fois le bruit mesuré : aucun détail ne peut être créé ni effacé au-delà du bruit.
  - *Fusionner* : 2 à 12 photos du même sujet (mode rafale de l'appareil photo du téléphone) sont alignées au sous-pixel et fusionnées (super-résolution ×2 possible).

- **Atelier** : agrandissement ×2 / ×4 d'une photo existante, par tuiles avec chevauchement (mémoire maîtrisée), en trois modes :
  - *Standard* : interpolation fidèle préservant les contours ;
  - *Photo compressée* : réduction des artefacts JPEG par filtre bilatéral avant agrandissement ;
  - *Texte & Documents* : netteté locale douce des contours.
  - Dosage du **grain d'origine** (0–100 %), **recadrage HD** ciblé, comparateur Avant / Après, export JPEG 98 % ou PNG avec conservation des EXIF.
- **Multi & Lot** :
  - fusion de 3 à 6 photos similaires (« rafale a posteriori ») : alignement par blocs, rejet des zones en mouvement, fusion ×2 ;
  - traitement par lot de 2 à 20 photos en tâche de fond (WorkManager), avec pause si batterie < 15 % ou chauffe sévère.

## Architecture

- **Kotlin + Jetpack Compose (Material 3)** : interface, WorkManager, export MediaStore / ExifInterface.
- **C++ (NDK, JNI)** : moteur `pixr_engine` (agrandissement, filtre bilatéral, fusion multi-photos avec alignement sous-pixel, amélioration automatique avec garde-fou de fidélité).
- Logique pure (dimensions, tuiles, plan d'amélioration, règles de lot et de fusion) isolée et couverte par des tests unitaires.


## Compilation

Prérequis : JDK 17, Android SDK (plateforme 35), NDK 28.2.13676358, CMake 3.22.1. Renseigner `sdk.dir` dans `local.properties` (non versionné).

```bash
./gradlew testDebugUnitTest   # tests unitaires
./gradlew assembleDebug       # APK debug : app/build/outputs/apk/debug/
```

`minSdk` 28, `targetSdk` 35.
