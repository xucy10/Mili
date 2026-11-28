This directory intentionally carries no Paper-side patches.

The intermediate `lmili` fork has ZERO diff against its input on the paper-server
repository: upstreams/lmili/paper-server's "lmili paperServer File Patches" commit
is empty (its parent is identical to Folia's output). All LMili changes live in the
NMS/moonrise tree and are carried by ../minecraft-patches/features/.

The retired copies that used to sit here are kept under ../paper-patches/merged-v3/
for audit only -- they target the pre-LMili Folia baseline and cannot be applied.
Do not point this fork's patchesDir at them.

Keep this file so the directory exists for the fork configuration.
