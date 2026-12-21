package com.example.delivery_backend.delivery;

import com.example.delivery_backend.common.ApiException;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBase;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.cos.COSObject;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdfparser.PDFParser;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;

final class PrintPdf {
    // Print files should contain ordinary page content. Require an exported static PDF for interactive documents.
    private static final Set<String> BLOCKED_KEYS = Set.of("AA", "JS", "JavaScript", "EmbeddedFiles", "EF",
            "XFA", "RichMediaContent", "RichMediaSettings", "Collection");
    private static final Set<String> BLOCKED_TYPES = Set.of("FileAttachment", "RichMedia", "3D", "Movie", "Sound", "Screen");
    private static final Set<String> BLOCKED_ACTIONS = Set.of("JavaScript", "Launch", "SubmitForm", "ImportData",
            "GoToE", "RichMediaExecute", "Rendition", "Movie", "Sound");
    private static final int MAX_OBJECTS = 150_000;

    private PrintPdf() {
    }

    /** Returns the page count. */
    static int validate(byte[] bytes) {
        if (bytes.length < 8 || bytes[0] != '%' || bytes[1] != 'P' || bytes[2] != 'D'
                || bytes[3] != 'F' || bytes[4] != '-') {
            throw invalid();
        }
        try (var input = new RandomAccessReadBuffer(bytes); var document = new PDFParser(input).parse(false)) {
            int pages = document.getNumberOfPages();
            if (document.isEncrypted() || pages < 1 || pages > 999) throw invalid();
            var pending = new ArrayDeque<COSBase>();
            Set<COSBase> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            add(document.getDocument().getTrailer(), pending, seen);
            while (!pending.isEmpty()) {
                switch (pending.removeLast()) {
                    case COSObject object -> add(object.getObject(), pending, seen);
                    case COSArray array -> array.forEach(value -> add(value, pending, seen));
                    case COSDictionary dictionary -> {
                        String subtype = dictionary.getNameAsString(COSName.SUBTYPE, "");
                        String action = dictionary.getNameAsString(COSName.S, "");
                        if (BLOCKED_TYPES.contains(subtype) || BLOCKED_ACTIONS.contains(action)) throw invalid();
                        dictionary.entrySet().forEach(entry -> {
                            if (BLOCKED_KEYS.contains(entry.getKey().getName())) throw invalid();
                            add(entry.getValue(), pending, seen);
                        });
                    }
                    default -> { }
                }
            }
            return pages;
        } catch (IOException | IllegalArgumentException | StackOverflowError e) {
            throw invalid();
        }
    }

    private static void add(COSBase value, ArrayDeque<COSBase> pending, Set<COSBase> seen) {
        if (value != null && seen.add(value)) {
            if (seen.size() > MAX_OBJECTS) throw invalid();
            pending.add(value);
        }
    }

    private static ApiException invalid() {
        return ApiException.unprocessable("PRINT_PDF_INVALID", "Use a readable PDF with 1 to 999 pages, no password or interactive content");
    }
}
