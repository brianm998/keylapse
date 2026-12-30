// ExtendScript has no guaranteed JSON object. Read only the generator's
// line-oriented array of [raw URI, target URI, format] triples. Never evaluate a manifest as code.
(function () {
    var folder = new File($.fileName).parent.absoluteURI;
    var jobs = new File(folder + "/jobs.json");
    var log = new File(folder + "/results.log");

    log.encoding = "UTF-8";
    log.lineFeed = "Unix";

    function render(raw, target, format) {
        var existing = {};
        for (var i = 0; i < app.documents.length; ++i) {
            existing[app.documents[i].id] = true;
        }
        var o = new CameraRAWOpenOptions();
        o.bitsPerChannel = format === "TIFF16" ? BitsPerChannelType.SIXTEEN : BitsPerChannelType.EIGHT;
        o.colorSpace = ColorSpaceType.SRGB;
        var doc = app.open(new File(raw), o);
        if (existing[doc.id]) throw Error("Document already open");
        try {
            var s;
            if (format === "JPEG") {
                s = new JPEGSaveOptions();
                s.quality = 12;
                s.embedColorProfile = true;
            } else {
                s = new TiffSaveOptions();
                s.imageCompression = TIFFEncoding.NONE;
                s.embedColorProfile = true;
                s.layers = false;
            }
            doc.saveAs(new File(target), s, true, Extension.LOWERCASE);
            return "OK " + Math.round(doc.width.as("px")) + " " + Math.round(doc.height.as("px"));
        } finally {
            doc.close(SaveOptions.DONOTSAVECHANGES);
        }
    }

    if (!jobs.open("r")) throw Error("Cannot read jobs");
    var old = app.displayDialogs;
    try {
        app.displayDialogs = DialogModes.NO;
        var index = 0;
        while (!jobs.eof) {
            var line = jobs.readln();
            if (line === "[" || line === "]") continue;
            var pair = /^\["([^"]+)","([^"]+)","(TIFF16|TIFF8|JPEG)"\],?$/.exec(line);
            if (!pair) throw Error("Invalid job");
            var status;
            try {
                status = render(pair[1], pair[2], pair[3]);
            } catch (e) {
                status = "ERROR " + String(e).replace(/[\r\n]+/g, " ");
            }
            if (!log.open("a")) throw Error("Cannot open result log");
            try {
                if (!log.writeln(index++ + " " + status)) throw Error("Cannot write result");
            } finally {
                log.close();
            }
        }
    } finally {
        app.displayDialogs = old;
        jobs.close();
    }
}());
