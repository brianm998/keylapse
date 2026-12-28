// ADOBE-1, Photoshop part. NOT run by the pipeline: Photoshop appears on screen, so the owner runs it.
// Put a file named jobs.txt beside this script. One job per line: INPUT_PATH<TAB>OUTPUT_TIFF_PATH
// Run: osascript -e 'tell application id "com.adobe.Photoshop" to do javascript file (POSIX file "/full/path/photoshop-render.jsx")'
// Writes one result line per job to jobs.log beside this script.
var here = File($.fileName).parent;
var jobs = new File(here + "/jobs.txt");
var log = new File(here + "/jobs.log");
jobs.open("r");
log.open("w");
var old = app.displayDialogs;
app.displayDialogs = DialogModes.NO;
try {
  while (!jobs.eof) {
    var line = jobs.readln();
    if (line.length == 0) continue;
    var parts = line.split("\t");
    var doc = null;
    try {
      var o = new CameraRAWOpenOptions();
      o.bitsPerChannel = BitsPerChannelType.SIXTEEN;
      o.colorSpace = ColorSpaceType.SRGB;
      doc = app.open(new File(parts[0]), o);
      var s = new TiffSaveOptions();
      s.imageCompression = TIFFEncoding.NONE;
      s.embedColorProfile = true;
      s.layers = false;
      doc.saveAs(new File(parts[1]), s, true, Extension.LOWERCASE);
      log.writeln("ok\t" + parts[1]);
    } catch (e) {
      log.writeln("FAILED\t" + parts[0] + "\t" + e);
    }
    if (doc) doc.close(SaveOptions.DONOTSAVECHANGES);
  }
} finally {
  app.displayDialogs = old;
  jobs.close();
  log.close();
}
