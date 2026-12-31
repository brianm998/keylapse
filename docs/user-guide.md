# Make a timelapse in Keylapse

Start with a folder of raw photos in capture order. **Keylapse never changes the source folder.** Keep the originals available even after importing. Keylapse reads them again to make the video.

## Install Keylapse

[DESIGN] Installers are built by the **Package** workflow in GitHub Actions and kept as workflow artifacts with a `SHA256SUMS` file. Nothing is published automatically. Each package carries its own Java runtime, FFmpeg, ffprobe and ExifTool, so you install no Java. RawTherapee stays separate: see the next section. Check a download with `sha256sum -c SHA256SUMS` (Linux) or `Get-FileHash` (Windows) before you run it.

- **Linux (x86_64), `.deb`:** `sudo apt install ./keylapse_*.deb`. This adds **Keylapse** to your applications menu and the `keylapse` command to `/usr/bin`. ExifTool needs Perl, which the package requires. Remove it with `sudo apt remove keylapse`.
- **Linux (x86_64), portable archive:** unpack `keylapse-*-linux-x86_64.tar.gz` anywhere. Start `bin/Keylapse`, or run `bin/keylapse` for the command line. Delete the folder to remove it.
- **Windows (x86_64), `.msi`:** run the installer. The command-line tool is `keylapse.cmd` in `app\resources\cli` inside the install folder (by default `C:\Program Files\Keylapse`). Add that folder to PATH if you want to type `keylapse`.

**The Windows installer is not signed.** Windows SmartScreen will say “Windows protected your PC” and name the publisher as unknown. Choose **More info**, then **Run anyway**, after you have checked the SHA-256 value. Signing needs a certificate that the project owner has not supplied; this note goes away when a signed installer is published. [UNTESTED] The exact wording of the warning varies by Windows version and has not been seen on a real machine.

Uninstalling removes the program only. Your photos, projects, working folders, preferences and engine checks (see [Find your files](#find-your-files-and-manage-disk-space)) stay where they are. Delete them yourself if you no longer want them.

## Set up a raw engine

The first-run guide lists what Keylapse found. You can choose **Skip** and return through **Help → First-run guide**. If you’re running from source, see the [build requirements](../README.md#requirements) and start the desktop app with `./gradlew :app:run` from the repository.

1. Install [RawTherapee](https://rawtherapee.com/downloads/). On Apple silicon, put the compatible app in Applications. On Linux, install your distribution’s `rawtherapee` package. On Windows, run the installer and add the folder containing `rawtherapee-cli.exe` to PATH.
2. Installed packages already include ExifTool, FFmpeg and ffprobe. Running from source, install [ExifTool](https://exiftool.org/) for import and [FFmpeg](https://ffmpeg.org/download.html) with ffprobe for video export and validation. Restart Keylapse after installing tools.
3. Choose **Check with a raw…** under the engine you want. Pick a detailed photo with both shadows and midtones. The check renders variations in a temporary folder and reports the result under the button. Repeat after an engine update.

On macOS you can also install [Adobe DNG Converter](https://helpx.adobe.com/camera-raw/using/adobe-dng-converter.html) for previews and [Photoshop](https://www.adobe.com/products/photoshop.html) through Creative Cloud for finals. Sign in to Photoshop first. Checking DNG Converter tests whether it can open the photo. Used alone, it gives 8-bit finals. Check Photoshop separately to enable its finals.

**Before checking Photoshop**, expect macOS to ask whether the requesting app may control Photoshop. Keylapse needs that access to open copies and render frames. If you refused, go to **System Settings → Privacy & Security → Automation**, turn on Photoshop under the app that requested access, then repeat the check.

An 8-bit final frame holds 256 shades per colour channel, which can leave visible bands in skies. A 16-bit frame can hold up to 65,536 shades per channel and gives you more room to adjust colour. The engine must pass the depth and settings checks on this computer for its version to be labelled 16-bit.


### Switch engine

A sequence can have keyframes for more than one engine. Click another engine in the **Engine** group on the left to make it the active one. Each engine keeps its own keyframes, base values and deflicker result, so switching never changes what the other engine has.

- If the active engine has no keyframes, or the engine you chose already has keyframes in this sequence, Keylapse switches at once. Nothing is created.
- If the active engine has keyframes and the chosen engine has none yet, a dialog asks, for example, **Re-create 12 keyframes for Adobe?** Nothing changes until you answer. The same settings can look different in another engine, so go through the keyframes again and adjust them after switching.
  - **Re-create** switches and puts exposure, temperature and tint keyframes on every frame that has a keyframe on any slider of the current engine, as one step you can undo. Exposure and temperature take the current engine's value at that frame (its curve, or its base value, without deflicker), limited to the new engine's range. Tint takes the new engine's default, because the tint scales differ. Sliders only one engine has get no keyframes.
  - **Cancel** keeps the current engine and changes nothing.
- If the chosen engine is not installed or does not work, Keylapse says why in the Engine group and changes nothing.

Once two engines have keyframes, they stay on the same frames. When you add, move, delete or suggest keyframes in one engine, the other engines that have keyframes follow in the same undo step: a new frame gets a keyframe on each slider that already has some, with the value that engine's curve had there, so its look at that frame does not change; a frame that is no longer a keyframe frame loses its keyframes in the other engines, and a moved keyframe takes the other engines' keyframes with it. Changing a value, or keying another slider on a frame that already has a keyframe, only affects the engine you are editing. A delete that also removes keyframes in another engine says so in the history.

After a re-create, every keyframe frame of the new engine counts as **not reviewed yet**, and so does a frame that is added later by matching the engines, in the engine you were not editing. The keyframe list marks these frames with ◇ and "(to review)" and shows a count such as "9 of 12 to review"; the thumbnail strip shows ◇ in place of ◆. A frame counts as reviewed when you edit it on that engine, or when it has been the current frame for one second with playback stopped (playing or scrubbing past does not count). **Mark all reviewed** clears the rest. Marks follow frames you move and go with frames you delete. Each engine has its own marks, and they are saved with the project. Reviewing is not a history step, undoing a re-create removes its marks, and the marks never block an export. A project that never switched engine shows no marks.

When two or more engines have keyframes, the playback bar shows a segmented control with their names, next to the **All frames | Keyframes** selector, and it stays in view like it. Click an engine to make it the active one, or choose **View → Next engine** (Command-E on macOS, Ctrl+E on Linux and Windows) to go to the next one. This is the same switch as in the left panel, so the sliders, curves, grid and thumbnail strip follow. An engine whose previews are not all finished shows how many are, for example `RawTherapee  412 of 832`. With only one engine set up, the control is not shown. Switching keeps the frame, zoom, pan, frame rate, loop, Compare reference and whether it is playing: playback carries on from the current frame with the other engine's pictures. Until a picture of the chosen engine is loaded, the previous one stays on screen, marked **Showing Adobe until RawTherapee is ready**, so you always know which engine a picture comes from. Keylapse also reads the chosen engine's pictures for the frames around the current one in advance, as far as the image memory limit allows. A switch is not a history step.
>
Re-create is in the history; undoing it returns to the engine you came from, and redo shows the new one. A plain switch is saved with the project but is not a history step and does not remove steps you can redo. Undo and redo show the engine that the step edited. Switching closes Suggest Keyframes, stops a running deflicker, and turns Boost off if the new engine cannot do it.

## Import and edit

### Import from a card

Choose **File → Import from Card…**, or **Import from card…** on the start screen next to **Open folder…**. ExifTool must be installed; the dialog says where to get it if it is missing.

When the dialog opens, Keylapse looks at the mounted volumes for cards: a card is a volume with a `DCIM` folder at its top. With one card, it is chosen under **From** for you. With several, a button for each, by volume name, lets you pick. With none, the dialog says so; insert the card and press **Look again**. Keylapse does not keep watching for cards, and it never replaces a source you chose yourself. A volume that is asleep or does not answer is left out after a few seconds and does not hold up the others. Only folder names are listed; nothing is read or written. Finding cards on macOS is [TESTED] with invented folders on a Mac; the Linux rules (`/media/<user>`, `/run/media/<user>`, `/media`) and the Windows rules (drive roots) are [TESTED] with invented folders only, and detection on real Linux and Windows machines is [UNTESTED].

You can also drop a card, its `DCIM` folder or a folder inside it on the window: the dialog opens with it as the source. If the dropped folder holds raws directly (for example a `DCIM` folder you copied to disk earlier), the dialog also offers **Open without copying**, which opens it as dropping an ordinary folder does.

1. Under **From**, choose the card (or any folder of raws). Keylapse shows how many photos it found, their total size, the dates they were taken and how many other files it will leave alone. Cancel stops the reading.
2. Under **To**, choose the folder that will hold the new sequence folder, and type a **Sequence name**. Characters the system does not allow are replaced.
3. Leave **Start the folder name with the date** on to get a folder such as `2026-12-28_Harbour`, using the first photo's date. Leave **Start each photo's name with its capture date and time** on to get names such as `20261228-063015_DSC00123.ARW`, from the camera's own clock. Turn either off to keep the plain names. The dialog shows the full folder and a real example name, and updates as you type. Your destination and both choices are remembered; the name and the card are not.
4. Select **Import**. It cannot start until there is a card with raws, a destination, a usable name and enough free space; the dialog says which is missing in a sentence.

#### Several timelapses on one card

When the photos on the card fall into separate shoots, the dialog lists them. Photos are grouped by capture time, camera by camera, so two cameras shooting at once stay apart; photos without a capture time form one last group. A new sequence starts after a gap [DESIGN] of the larger of 10 minutes and 10 times the usual gap between neighbouring photos, so a timelapse with long intervals is not broken up. Change it under **New sequence after a gap of … minutes**; the list updates at once, and names you typed stay with a group that still starts with the same photo. **Import as one sequence** turns splitting off.

Each group has a tick box, its start and end time, photo count and size, and its own name. All start ticked: nothing is left out unless you untick it. Default names are `<Sequence name>-1`, `-2` and so on, or `Sequence-1` when you gave no name. Two ticked groups that would use the same folder stop the import. Each ticked group is copied to its own folder; free space is checked once for all of them, progress covers the whole import, and the summary is per group. A failure in one group does not stop the others, and only a group with every photo copied and checked is called complete. One imported group opens as described below; with several, each complete group has an **Open** button. The summary says how many photos on the card were not selected; they stay on the card.

The card is never changed: Keylapse only reads it. Every photo is copied to a temporary part file, read back and compared with the original by checksum, and only then given its name. Nothing already in the destination is replaced. If the folder already exists, photos are added to it; an identical photo that is already there is left as it is, and a different file with the same name gets a number such as `-2` before the extension. Photos without a capture date keep their names. While a copy runs the dialog shows photos and bytes done, the current file and the time left. **Cancel** keeps the photos already copied and removes the unfinished one. Quitting during a copy cancels it first. You cannot open another folder until the import ends.

The summary lists what was copied, what was already there, what was renamed because of a name clash, what had no capture date and any photo that failed, by name. Only a result with no failures and no cancellation says that every photo was copied and checked. Keylapse never tells you to erase the card; that is your decision, after you have checked the copy.

When every photo is copied and checked, Keylapse opens the new sequence by itself, with its frames in capture order, and closes the dialog. Edits of the project that was open are saved first; if that save fails, nothing is opened and the dialog says so. If opening fails (for example, no engine is installed), the dialog stays up, says the photos were copied safely and where they are, and says what went wrong with opening; the copy is still reported as complete.

If any photo failed or you cancelled, nothing opens. The dialog lists the failed photos and says the card is still needed, so do not erase it. **Try again** copies only what is missing and then opens the sequence. **Open anyway** first explains that a project keeps the frames it started with: photos imported later are reported as new and do not join it. If the folder already holds a project, it opens with its edits, and the dialog says how many photos of this import are not in it.

Choose **File → Open Folder…** (Command-O on macOS, Ctrl+O on Linux and Windows) or drop the folder onto the window. Select the folder holding the raws directly. Keylapse sorts by capture time, then file name. Review warnings about unreadable files, mixed cameras or different frame sizes. Check the engine on the left before editing. The project remembers its engine and version.

![Frame workspace with a generated landscape, keyframes on the left, controls on the right and thumbnails below](design/mockup-frame.png)

[DESIGN] This offscreen illustration uses generated images. Some controls shown are planned.

1. Select the first frame in the strip. Adjust a slider such as **Exposure** to create a keyframe for that setting.
2. Select a later frame and adjust the same slider. Keylapse fills in the values between the two keyframes and holds the end values outside them. For a gradual brightening, try 0 EV at the start and +1 EV at the end.
3. Use the arrows beside a slider to revisit its keyframes. Toggle its keyframe indicator to add the current value or remove that keyframe. Even with several frames selected, sliders edit the current frame.
   The **Color** group holds **Temperature**, **Tint**, **Vibrance** and **Saturation**; **Exposure** is in the first group. Vibrance and Saturation start at 0, which leaves the picture as it was. [TESTED] Both sliders change the render in RawTherapee 5.13 and through Adobe DNG Converter 19.1 (see docs/results/controls.md). [UNTESTED] Photoshop finals for these two sliders. The **Tone** group holds Contrast, Highlights, Shadows, Whites and Blacks with Adobe, and Brightness, Contrast, Black point and the Shadows/Highlights pair with RawTherapee; **Presence** holds Clarity and Dehaze (Adobe only). They start at their neutral value, which leaves the picture as it was. [TESTED] Each changes the render in RawTherapee 5.13 and through Adobe DNG Converter 19.1. [UNTESTED] Photoshop finals for the Adobe ones.
4. To move between keyframes of every slider, use **◆‹ Keyframe** and **Keyframe ›◆** in the playback bar, or **Edit > Previous keyframe** and **Next keyframe** (Cmd+Option+Left and Right on a Mac, Ctrl+Alt+Left and Right elsewhere). They jump to the nearest frame that has a keyframe on any slider and are dimmed when there is none in that direction.
5. To move a keyframe to another frame, press its marker on a curve and drag sideways. The target frame is shown while you drag; the value does not change. Release to drop it (one undo step). A frame that already has a keyframe for that slider is marked in red and the keyframe stays where it was, as it does when you press Escape. Pressing anywhere else on the curves still scrubs, and hidden curves cannot be grabbed.
6. Play the sequence to judge the transition. Use **Grid** to find outliers, **Grid** with **Keyframes** selected to compare colour between keyframes and **Compare** to check two frames side by side.

While you drag a slider, the picture is marked **approximate**. Where the frame has a small proxy made by Keylapse, the picture is a real render from that proxy, a new one each time the last one finishes; between renders Exposure, Temperature and Tint are estimated from the newest one. Other frames wait until you release, then they are rendered once for the final value, and the full picture replaces the approximate one. Without a proxy for the frame, the picture is only an estimate for those three sliders and says **waiting** for the others. [DESIGN] [UNTESTED] with the real engines.

To look at only the frames you have keyed, use the **All frames | Keyframes** selector at the right end of the playback bar (it stays in view when the bar's other controls scroll) and choose **Keyframes**, or choose **View → Show only keyframes** (Command-K on macOS, Ctrl+K on Linux and Windows). The menu item and the switch always agree. The thumbnail strip, the grid and the curves all follow it, and the selector shows how many frames are shown, for example `12 of 832`. **Previous** and **Next** still step through every frame, including those between keyframes. With **Keyframes** selected, each grid tile also shows its temperature and tint (as the sliders show them), with a ◆ after each value that has a keyframe on that frame. On narrow tiles they sit on lines of their own above the frame number so nothing is cut off. Beside the **Thumbnail size** slider, the **Fit** button makes the grid show all the shown frames as large as possible without scrolling, until they would be narrower than the minimum photo size (then it scrolls). Fit is on for **Keyframes** and off for **All frames**, and it is remembered separately for each while the sequence is open. Moving the slider turns Fit off and uses the slider's size; clicking **Fit** turns it on again. Adding or removing a keyframe and resizing the window update the fitted layout. With **All frames** selected, or for an engine without these sliders, the grid shows no such captions, and the thumbnail strip never does. The filter changes only what you see: it doesn't change your edits, and it resets to **All frames** when you open another sequence.

To compare colour across your keyframes, choose **Keyframes** in the playback bar selector and open **Grid**. With Keyframes selected the grid fits the keyframed frames in the window together (the **Fit** button beside the size slider), and each tile shows its temperature and tint with a ◆ after each value that has a keyframe on that frame. Click a tile to make it the current frame, and double-click to open it in **Frame**.

In **Compare**, choose **Engines** (next to **Frames** and **Before / After**) when two or more engines have keyframes. It shows the current frame rendered by the active engine on the left and by another engine on the right, each pane labelled with the engine's name. With more than two engines set up, buttons for the others let you pick the one on the right. Zoom and pan are linked, and moving to another frame updates both panes. Boost applies to both sides; a pane whose engine has no Boost says so and shows the normal picture. A missing or failed preview, or an engine that cannot render, shows its state on its own pane only. **Play** still goes to the **Frame** view. If an engine stops having keyframes while Engines is open, Compare goes back to **Frames**.

To see colour casts while you set temperature and tint, turn on **Boost** with the **Boost** button on the playback bar, or **View → Boost** (Command-B on macOS, Ctrl+B on Linux and Windows). The button, the menu item and the shortcut always agree. While Boost is on, photos show with Vibrance and Saturation at their maximum, whatever the frame's own values are. Temperature, tint, exposure and deflicker stay as you edited them, and the sliders keep showing, and editing, the real values. A **Boost** label on the photo, and on each boosted tile in the grid and the thumbnail strip, tells you the colours are boosted. Boost applies to the frame, grid, compare (both sides) and thumbnail views, and the histogram follows the picture shown. While a frame is still being boosted you see its normal picture with the usual rendering mark. During playback the normal pictures are shown, labelled **Boost paused**, and boost returns when playback stops. Boost is disabled, with the reason, if the engine does not offer both sliders. Boost is for viewing only: it never changes your project, keyframes, undo history, deflicker or curves, and **it never affects the export**. It is off whenever you open or close a sequence and is not saved.

### Suggest keyframes

[DESIGN] Not yet tried by hand on a screen; the behaviour is covered by tests with the fake engine.

After you import a new folder, Keylapse opens **Suggest Keyframes** so the sequence does not start with none. Open it again at any time with **Edit → Suggest Keyframes…** or the **Suggest keyframes…** button in the Keyframes section of the left panel (both need an open sequence). Opening a saved project, including by choosing its folder again, does not open it.

Keylapse measures only the frames it needs, from small previews, so the app stays usable meanwhile. The dialog shows how many frames were measured and how many keyframes it suggests, with the suggested frames as thumbnails and their frame numbers. If the camera's exposure changes between suggested frames, it also looks at the frame in between.

- **Maximum:** leave empty for no limit, or give 2 or more.
- **Sensitivity:** fewer or more keyframes. Changing it or the maximum plans again from what is already measured; nothing is rendered twice.
- **Sliders that get keyframes:** Exposure, Temperature and Tint are ticked by default; the list comes from the engine.
- **Add to them or Replace them** appears only when the project already has keyframes. Add is the default. Replace affects only the ticked sliders and keeps the look roughly, but loses detail between the new keyframes.

**Skip** closes the dialog and changes nothing, even while it is still measuring. **Add keyframes** puts the keyframes on the ticked sliders as one step you can undo. If a photo cannot be read, a neighbour is measured instead and the dialog says so. If there is no engine, it is not the version the project uses, or the source folder is missing, Keylapse suggests keyframes by length alone and says so. Closing the sequence, opening another or quitting stops the measuring.

## Check for flicker

Look for rapid brightness jumps during playback. Compare the luminance curve above the thumbnails with the camera exposure curve. Wait for previews to finish before judging gaps. If one frame looks wrong, check its neighbours and adjust exposure with keyframes to keep the correction local.

**Deflicker [DESIGN]** is planned. The current panel has no automatic correction button. The intended tool will measure rendered previews and smooth short brightness changes in a separate exposure layer so your keyframes remain editable.

## Export and resume

Choose **Export** and try a short range first. At 24 frames per second, 240 photos give ten seconds of video. Pick **Sharing** for a compact HEVC copy, **Editing** for ProRes 422 HQ, or **Highest quality** for a larger ProRes 4444 master. Choose the width, frame rate and a new movie name outside the source folder. Choose the **Photo format** (explained below). Review the size estimate and select **Start export**. At the top, **Save** chooses what the export keeps (explained below). The video codec’s bit depth cannot recover shades lost in an 8-bit final frame.

**Save.** **Video** is the default: you get the video, and the developed photos are temporary and deleted after each chunk is made into video. **Photos** keeps the developed photos and makes no video, so it needs no FFmpeg and no codec, width or frame-rate choice; the photos are always full size. **Both** makes the video and keeps the photos. For Photos and Both you choose a **new** folder for the photos (the usual **Choose…** button, and a name). Keylapse refuses a folder that already exists or lies inside your photo (source) folder, also when it is reached through a link, and it never replaces a file. The photos are named after the folder and the frame's number, for example `shots_00001.tif`, so a frame that failed leaves a visible gap. While the export runs the photos are in a folder named like the one you chose with `.unfinished` added beside it, and Keylapse renames it only when the export is complete. If frames failed, Keylapse says the photo set is incomplete and it keeps the `.unfinished` name. Keylapse checks the free space for the photos on the disk that will hold them, in addition to its working space. If you stop an export and continue it, Keylapse checks every kept photo (size and checksum) and makes a chunk again if one is missing or changed.

On the command line, `--save video|photos|both` and `--photos-dir <new folder>` do the same; `--out` is needed only when a video is saved.

**Photo format.** Before the video is made, Keylapse develops each photo into a temporary picture file. You choose the kind of file:

- **16-bit TIFF** keeps every shade the raw photo holds. It is the default, and the best choice for skies and other smooth gradients. It needs the most temporary working space.
- **8-bit TIFF** keeps fewer shades, so it uses about half the space, but gradients such as skies can show banding (visible steps instead of a smooth fade).
- **JPEG** is the smallest and quickest to write. It is also 8-bit, and it adds a little compression, so use it when disk space matters more than the last bit of quality.

With Video, each choice shows the temporary working space it needs for one chunk of photos, and these photos are deleted after the video is made. With Photos or Both, each choice shows the total space all the photos will take. At 6000×4000, 832 photos take about 120 GB as 16-bit TIFF, 60 GB as 8-bit TIFF and 14 GB as JPEG [calculated from three measured frames]. A choice your engine cannot make is greyed out with the reason, for example "16-bit needs Photoshop"; without Photoshop, Keylapse offers 8-bit TIFF as the default. Keylapse remembers your choice in the project, and an export you stop and continue keeps the format it began with. If you chose 8-bit, Keylapse does not ask you to install Photoshop.

**Several engines in one go.** When two or more engines are set up for the sequence (each has at least one keyframe), the Export dialog lists them with tick boxes; the active engine is ticked. With one set up, the dialog looks as before. Each ticked engine makes its own export from its own keyframes, base values and deflicker result, one after another, and you give one base name: each file or photo folder gets the engine added, for example `Harbour-rawtherapee.mov` and `Harbour-adobe.mov`. Frame range, rate, size and photo format are shared. The summary lists every ticked engine with its bit depth and warnings, the total estimated size, and checks the free space for all the outputs together. A problem with one ticked engine (a new version since its settings were made, a check that failed, a photo format it cannot make, an output name that is taken) stops the start and names it; untick it to go on without it. Keylapse reads the project once at the start, so edits and engine switches while it runs change nothing in it. The progress shows which engine and which of how many. A failure or an incomplete result in one engine does not stop the next; Cancel stops the current one and the rest. The end view lists each engine's result with its file and any missing frames, and it says all are ready only when every engine finished. After quitting, **Continue** finishes the stopped engine and then the ones not started, with the choices made at the start; engines that finished are not made again. If an engine's settings changed since, Keylapse refuses to continue that one and says why. **[DESIGN]**, covered by unit tests with the fake engine and offscreen pictures, not yet tried by hand.

Each engine keeps its own stopped export, so a stopped export with one engine survives a complete export with the other. Default names hold the engine, such as `Harbour-rawtherapee.mov`, and follow a change of engine until you edit them; two exports with default names never replace each other. When you open a sequence, each stopped export is offered with its engine named, and leaving one keeps the others. The command line keeps the names you give. If you need to quit, choose **Stop and quit**. Keylapse keeps finished chunks. Reopen the same project with **File → Open Recent** and select **Continue**. Leave the originals, project, engine and export settings unchanged so saved chunks can be reused. If they no longer match, start a fresh export. An export stopped before **Vibrance** and **Saturation** were added cannot be continued: Keylapse says the settings differ, changes nothing, and offers to start again, so frames made with different settings never end up in one video. Check any missing-frame report before sharing a movie.

## Find your files and manage disk space

Edits are saved automatically in `sequence.keylapse.json`, in a folder for each sequence under **Projects** below. Open the photo folder again, or use **Open Recent**, to continue where you left off. Clearing system caches doesn’t remove your edits. Projects saved in the cache by earlier versions move here when you open them. When you back up the project file, keep the copy outside the photo folder.

Photos added to the folder later are reported but don’t join the saved project. To start over with every photo, quit Keylapse, move that sequence’s project file somewhere else, then open the folder again. This starts without your edits.

| System | Working folders | Projects | Preferences, recent projects and checks |
| --- | --- | --- | --- |
| macOS | `~/Library/Caches/Keylapse` | `~/Library/Application Support/Keylapse/projects` | `~/Library/Application Support/Keylapse` |
| Linux | `~/.cache/keylapse` | `~/.local/share/keylapse/projects` | `~/.local/share/keylapse` |
| Windows | `%LOCALAPPDATA%\Keylapse\Cache` | `%APPDATA%\Keylapse\projects` | `%APPDATA%\Keylapse` |

Linux uses XDG_CACHE_HOME and XDG_DATA_HOME when set. Each sequence has one preview storage target of 12 GiB, shared by the Frame view, the filmstrip, the grid and the curves, and a separate 256 MiB for thumbnails. When an engine has keyframes in the sequence, its previews are made too, after the engine in use is done and never during playback. Older previews are removed as space is needed. Files in use may take the cache over its target. Temporary finals and saved video segments need extra space.

When Adobe DNG Converter is installed (on macOS; Linux and Windows make none yet), Keylapse also makes small raw copies called proxies in the sequence’s `proxies` folder, in the background and never during playback or an export. They take about 4.3 MB per photo (a 24-megapixel camera): about 6.3 GB for 1,472 photos. Keylapse keeps them under 12 GiB per sequence and removes the least recently used first. Building them needs about 64 MB of free space per photo being converted, in `proxies/scratch`, which is emptied after each batch. Once a photo has a proxy that passed Keylapse’s accuracy check, previews are first drawn from it, so they appear sooner. In the Frame and Compare views a small **draft** mark at the top of the picture says that the picture came from the proxy and the sharp preview is on its way. It starts only after the frame has been current and unchanged for a moment (0.3 seconds), so stepping, scrubbing and playback never start one. The sharp picture then replaces the draft at the same zoom and position, and the mark goes. Frames you are not looking at, and the filmstrip and grid, stay at the draft and show no mark; during playback no mark shows either. Final frames never come from proxies. Without the converter, or when there is too little free space, no proxies are made and nothing else changes. Keylapse never changes your photo folder for this.

To reclaim space, quit Keylapse and clear only the sequence’s `previews` folder, and its `proxies` folder if you want the proxies gone too. Keylapse can rebuild both. Keep `segments` for interrupted exports. Your finished movie goes to the destination you chose.

## Settings and Debug behaviours

Open **File → Settings…** (Cmd+comma on a Mac, Ctrl+comma on Linux and Windows). The Mac app menu is not used; the item sits in the File menu [UNTESTED on a Mac]. Settings are kept in `settings.json` in the preferences folder listed below.

**Debug behaviours** is off until you turn it on, and stays as you leave it after a restart. The first time you turn it on, Keylapse explains that test data can be uploaded to GitHub, that this needs `~/.config/keylapse/github.env`, and that you can enter the key in Settings. You can skip this and work locally. The notice shows once.

With Debug behaviours on, Settings shows the **GitHub key**, the **repository** name, the **local corpus folder** and the **GitHub size cap** (200 GB by default). The key is masked when you type it. After it is saved it is never shown again; the window says **Saved** and offers **Replace** and **Remove**. Saving writes `KEYLAPSE_CORPUS_TOKEN=…` to `github.env` (an older `GITHUB_TOKEN=…` line is still read when there is no new one) through a temporary file only you can read and write (mode 0600; an owner-only access list on Windows). Other lines already in that file stay. The key is never written to the project file, diagnostics or logs.

### Export Test Data

With Debug behaviours on, **File → Export Test Data…** (enabled after a complete render of the whole sequence with the current settings) opens a confirmation inside the window. It shows the number of frames, the picture size, each engine with its version, whether it rendered and its keypoints, the local space needed and free, and the upload size against your cap. It has two buttons, **Proceed** and **Cancel**; Cancel writes nothing.

- Too little local space is said and Proceed is disabled. So is an engine without a keyframe at the first and last frame.
- If a file is over GitHub's limit or your size cap, the dialog says Proceed will save locally only. GitHub publishes no remaining-space figure for release files, so Keylapse cannot tell whether the repository has room.
- Without `github.env` the data is saved locally only. If the sequence is already stored, only its settings are updated.
- The photos keep their metadata (serial number, location, name) and go to a private repository.

Proceed copies the photos into the local corpus, then uploads them in the background with a progress panel and Cancel. You can keep editing; the data is what the dialog showed. Quitting while it runs asks first. Both parts continue where they stopped the next time you use Proceed, also after quitting. If the upload fails, the verified local copy is kept and the result says so.

## Manage the test corpus from the command line

These commands need no engine. The corpus folder is the one-line file `~/.config/keylapse/corpus-folder`, else `test-corpus` in the preferences folder; `--folder` overrides both. GitHub needs the token and repository described above (`KEYLAPSE_CORPUS_TOKEN`, `KEYLAPSE_CORPUS_REPO`); without them the commands that need GitHub say so and the local ones still work. A sequence is named by its ID (four characters are enough) or its label.

- `keylapse corpus list` shows each sequence with size class, resolution, frames, engines, its cases (active or inactive) and where it is stored: local, GitHub or both. `--local` does not ask GitHub.
- `keylapse corpus add-case <sequence> <from> <to>` adds a shorter case between two keypoints of the sequence.
- `keylapse corpus deactivate <sequence> [<from> <to>]` switches one case, or all cases, off. The photos and the case stay stored; no way of running the corpus uses an inactive case. `activate` switches it on again.
- `keylapse corpus remove <sequence> [<from> <to>] [--local|--github] [--yes]` first lists every file it would delete here and on GitHub, says that this cannot be undone, and asks you to type `yes`. Anything else changes nothing (exit code 130). Without a terminal it refuses unless `--yes` is given. Removing a case while another case of the sequence is left only edits the manifest; the photos stay. Removing the last case deletes the photos too. Only files that the manifest names, inside the corpus folder, are deleted; any other file there is kept and listed, and so is its folder. Frames go first and the manifest last, so a removal that was interrupted is finished by running it again.
- `keylapse corpus fetch [<sequence> [<from> <to>]]` downloads the photos that are missing here (all sequences, one sequence or one case).
- `keylapse corpus sync` compares the local and GitHub catalogues. A sequence on one side only is sent or received with its photos. A changed manifest (cases, active flags, settings) goes to the side that did not change it since the last sync. If both changed, or the two differ and there is no record of an earlier sync, it reports a conflict, writes nothing and exits with code 3. The record of the last sync is kept in `.sync` in the corpus folder. An upload by Export Test Data writes it too, so a case you add afterwards is sent by the next sync.

Exit codes follow `render`: 0 done, 1 failed, 2 bad input, 3 incomplete (a conflict, or a transfer that stopped; run it again), 130 you refused the confirmation. [TESTED: generated files and a loopback fake of GitHub, JDK 21; not run against the real repository.]

## Common problems

- **Engine missing** — Check that the command-line program is installed, restart Keylapse and inspect the start screen for missing tools. The command-line tool’s `keylapse doctor` lists paths and versions.
- **Check failed** — Try a different raw with detail and normal exposure. An all-white or nearly black frame may have too few levels to measure. Check Automation access if Photoshop was refused.
- **Source missing** — Reconnect the drive and restore the original folder and file names before reopening the project.
- **Export blocked** — Check free space on both the working and destination drives. If FFmpeg lacks the HEVC encoder, try Editing. For a failed frame, check the named raw is readable and retry.

Keylapse is an independent project and is not affiliated with or endorsed by Adobe, RawTherapee or LRTimelapse.
