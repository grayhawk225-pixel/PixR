# Banc de test du moteur d'amélioration

Mesure objective de la qualité du moteur natif (`pixr_engine.cpp`) **sans téléphone**, sur la fusion de photos de galerie
(`GalleryBench`) : scène connue, bruit réaliste, décalages sous-pixel.

```bash
tools/bench/run.sh 4 0.85    # nombre de photos fusionnées, niveau de bruit
```

Prérequis : `g++`, un JDK. Le moteur est compilé pour le PC avec `-DPIXR_BENCH` (les variables d'environnement de réglage
`PIXR_*` ne sont lues que dans cette configuration, jamais dans l'application).

Les mesures du PC ne remplacent pas un test sur le téléphone : elles servent à comparer deux versions du moteur.
