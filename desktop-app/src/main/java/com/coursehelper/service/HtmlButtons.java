package com.coursehelper.service;

import com.coursehelper.model.PageFlow.Step;
import org.jsoup.Jsoup;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Parse a local snapshot without loading its resources or running scripts. */
public final class HtmlButtons {
    public static List<Step> read(File file) throws IOException {
        if (file.length() > 8_000_000) throw new IOException("HTML 文件不能超过 8 MB");
        var document = Jsoup.parse(file, null);
        var buttons = new ArrayList<Step>();
        for (var el : document.select("button, a[href], [role=tab], [role=option], [role=button], [onclick], summary, input[type=button]")) {
            if (el.closest("form, dialog, [hidden], [disabled], [aria-hidden=true], [role=dialog]") != null) continue;
            String label = el.text();
            if (label.isBlank()) label = el.attr("aria-label");
            if (label.isBlank()) label = el.attr("title");
            if (label.isBlank() && el.is("input")) label = el.val();
            if (label.isBlank() || label.length() > 120) continue;
            String selector = el.id().matches("[a-zA-Z_][-a-zA-Z_0-9]*") ? "#" + el.id() : el.normalName();
            buttons.add(new Step("click", selector, label));
            if (buttons.size() == 500) break;
        }
        return buttons;
    }
}
