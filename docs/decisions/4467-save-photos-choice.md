# 4467: saving the developed photos

**Decision [DESIGN].**

- The choice is Video (default), Photos or Both. Photos are kept only in a new folder the user chose; it must not exist and its real parent must be outside the source folder.
- The set is built in `<name>.unfinished` beside the target and renamed when no frame is missing; an incomplete set keeps the temporary name. Names are `<name>_<frame number, 5 digits>.<ext>`, so a failed frame is a gap.
- The journal records every photo's size and SHA-256. A chunk counts as finished only if its segment and photos still match. Unlisted files in the unfinished folder that follow the naming pattern are removed on continuing.
- The fingerprint changes only when photos are saved, so Video journals written before this change continue as Video.
- Photo space is checked on the volume that holds the folder (added to the working space when it is the same volume). JPEG is counted at 0.75 bytes per pixel, the top of the 0.6 to 0.75 measured.
