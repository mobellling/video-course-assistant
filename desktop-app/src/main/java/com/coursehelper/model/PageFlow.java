package com.coursehelper.model;

import java.net.URI;
import java.util.List;
import java.util.Locale;

public record PageFlow(String page, boolean automatic, boolean play, List<Step> steps) {
    public static String scope(String url) {
        URI uri = URI.create(url == null ? "" : url.strip());
        if (uri.getHost() == null || uri.getUserInfo() != null || !List.of("http", "https").contains(uri.getScheme().toLowerCase(Locale.ROOT)))
            throw new IllegalArgumentException("请输入完整的 HTTP 或 HTTPS 网址");
        int port = uri.getPort();
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        if (port == (scheme.equals("https") ? 443 : 80)) port = -1;
        return scheme + "://" + uri.getHost().toLowerCase(Locale.ROOT) + (port < 0 ? "" : ":" + port)
                + (uri.getRawPath().isEmpty() ? "/" : uri.getRawPath());
    }

    public PageFlow {
        page = scope(page);
        steps = List.copyOf(steps);
        if (steps.isEmpty() || steps.size() > 30) throw new IllegalArgumentException("流程应有 1 到 30 步");
    }

    public record Step(String kind, String target, String label) {
        public Step {
            target = target.strip();
            label = label.strip().replaceAll("\\s+", " ");
            if (target.isEmpty() || target.length() > 512 || label.length() > 120)
                throw new IllegalArgumentException("请填写目标，目标最多 512 字符，按钮文字最多 120 字符");
            switch (kind) {
                case "click", "point" -> {
                    if (label.isEmpty()) throw new IllegalArgumentException("请填写按钮的完整文字或无障碍名称");
                    if (kind.equals("point")) {
                        String[] xy = target.split(",", -1);
                        if (xy.length != 2) throw new IllegalArgumentException("请在截图上点选目标位置");
                        for (String s : xy) {
                            double n = Double.parseDouble(s);
                            if (!(n >= 0 && n < 100)) throw new IllegalArgumentException("位置百分比应在 0 到 100 之间");
                        }
                    }
                }
                case "wait" -> {
                    int ms = Integer.parseInt(target);
                    if (ms < 100 || ms > 15000) throw new IllegalArgumentException("等待范围为 100 到 15000 毫秒");
                }
                case "scroll" -> {
                    int px = Integer.parseInt(target);
                    if (px < -5000 || px > 5000 || px == 0) throw new IllegalArgumentException("单次滚动 1 到 5000 像素，负数向上");
                }
                default -> throw new IllegalArgumentException("未知操作");
            }
        }
    }
}
