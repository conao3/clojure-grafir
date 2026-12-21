import Leanassay
import Grafir.Cost

open Plausible

set_option assay.maxSize 5 in
#assay Grafir.Cost.costBound Grafir.Cost.costWith using Grafir.Cost.costBound_ge_self
  Grafir.Cost.costBound_leaf Grafir.Cost.costBound_sound Grafir.Cost.costBound_sound_clamp
  Grafir.Cost.costBound_mono Grafir.Cost.costBound_attained
