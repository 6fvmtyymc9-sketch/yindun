package com.yindun.child;

/** 仅整理银盾生成的界面文案，原始预警、短信原文和阶段判定保持不变。 */
final class AlertCopy {
    private AlertCopy() {}

    static String title(String title) {
        if ("妈妈收到一条短信，AI 觉得可疑".equals(title)) return "妈妈收到一条可疑短信";
        return title;
    }

    private static final String[][] KINDS = {
            {"公安|警察|检察|法院|洗钱|安全账户|通缉|配合调查|冻结", "冒充公检法"},
            {"客服|退款|理赔|快递|订单|质量问题", "冒充客服退款"},
            {"医保|社保|养老金|补贴|卫健委", "冒充医保社保"},
            {"投资|收益|理财|回报|带单|内幕", "虚假投资理财"},
            {"换号|新号|我是你儿子|我是你女儿|出事了|急用钱", "冒充亲人"},
            {"刷单|返利|佣金|兼职", "刷单返利"},
            {"验证码|贷款|征信|额度", "贷款征信诈骗"},
    };

    /** 按原因和正文里的关键词归到一类骗局，认不出来返回空串 */
    static String kind(String... parts) {
        StringBuilder all = new StringBuilder();
        for (String p : parts) if (p != null) all.append(p).append(' ');
        for (String[] k : KINDS) {
            if (java.util.regex.Pattern.compile(k[0]).matcher(all).find()) return k[1];
        }
        return "";
    }

    /** 「妈妈收到可疑短信」→「妈妈收到可疑短信（疑似冒充公检法）」；详情页会把括号拆成副标题 */
    static String titled(String title, String kind) {
        if (kind.isEmpty() || title == null || title.contains("（")) return title;
        return title + "（疑似" + kind + "）";
    }

    /** 正文里带了原文摘录（「…」）就只给原文，关键词留到详情页 */
    static String quoted(String body) {
        if (body == null) return "";
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("^(来自 ?[^：:]*[：:])\\s*「([^」]+)」").matcher(body);
        return m.find() ? m.group(1) + "“" + m.group(2) + "”" : "";
    }

    static String body(String body) {
        if (body == null) return "";
        String q = quoted(body);
        if (!q.isEmpty()) return q;
        if (body.startsWith("AI 复核判定为可疑：")) {
            return "复核发现可疑内容：" + body.substring("AI 复核判定为可疑：".length());
        }
        if (body.startsWith("未绑定家人号码，演示号码拨出")) {
            return body.replace("演示号码拨出", "已拨出测试号码");
        }
        return hits(body.replace("规则没命中关键词；端侧小模型判为可疑", "短信内容可疑")
                .replace("端侧小模型判为可疑", "短信内容可疑"));
    }

    private static final java.util.regex.Pattern HIT =
            java.util.regex.Pattern.compile("([^、，,()（）\\s：:+]+)\\s*[（(]\\s*[+·・]?\\s*\\d+\\s*[）)]");

    /** 「来自 95188：安全账户(+40)、涉嫌(+20)、洗钱(+30)」→「来自 95188：提到“安全账户”“涉嫌”“洗钱”等骗子常用说法」 */
    static String hits(String s) {
        java.util.regex.Matcher m = HIT.matcher(s);
        java.util.List<String> words = new java.util.ArrayList<>();
        int first = -1, last = -1;
        while (m.find()) {
            if (first < 0) first = m.start();
            last = m.end();
            if (words.size() < 3) words.add(m.group(1));
        }
        if (words.isEmpty()) return s;
        StringBuilder b = new StringBuilder("提到");
        for (int i = 0; i < words.size(); i++) b.append(i == 0 ? "" : "、").append('“').append(words.get(i)).append('”');
        b.append(words.size() >= 3 ? "等说法" : "");
        return s.substring(0, first) + b + s.substring(last);
    }

    static String named(String value, String name) {
        return value.startsWith("妈妈") ? name + value.substring(2) : value;
    }

    static String evidence(String part) {
        String s = part.trim().replaceFirst("^S[0-4]\\s*", "");
        if (s.startsWith("转写来源") || s.startsWith("专用模型") || s.equals("仅规则判定")
                || s.startsWith("第二票") || s.startsWith("第三票") || s.startsWith("SFT")) return "";
        String shown = body(s).replaceFirst("^AI 复审[:：] *", "");
        return shown.matches(".*(模型|MaaS|API Key|SFT|第二票|第三票).*") ? "" : shown;
    }
}
