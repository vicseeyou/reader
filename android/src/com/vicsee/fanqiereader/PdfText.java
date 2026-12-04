package com.vicsee.fanqiereader;

import android.content.Context;

import com.tom_roush.pdfbox.android.PDFBoxResourceLoader;
import com.tom_roush.pdfbox.pdmodel.PDDocument;
import com.tom_roush.pdfbox.text.PDFTextStripper;

import java.io.ByteArrayInputStream;

/** 用内置 PDFBox 提取 PDF 文本层（扫描版/图片型 PDF 没有文字层，暂不支持）。 */
public final class PdfText {

    private PdfText() {
    }

    public static String extract(Context context, byte[] data) throws Exception {
        PDFBoxResourceLoader.init(context.getApplicationContext());
        PDDocument doc = null;
        try {
            doc = PDDocument.load(new ByteArrayInputStream(data));
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            String text = stripper.getText(doc);
            if (text != null) {
                text = text.replace("\uFFFC", "").replace("\u0000", "");
            }
            if (text == null || text.replaceAll("\\s", "").length() < 50) {
                throw new Exception("PDF 里没有可提取的文字（可能是扫描版/图片型 PDF）");
            }
            return text;
        } finally {
            if (doc != null) {
                try {
                    doc.close();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
