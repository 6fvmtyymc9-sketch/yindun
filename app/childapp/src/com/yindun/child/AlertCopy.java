package com.yindun.child;

/** 仅整理银盾生成的界面文案，原始预警、短信原文和阶段判定保持不变。 */
final class AlertCopy {
    private AlertCopy() {}

    static String title(String title) {
        if ("妈妈收到一条短信，AI 觉得可疑".equals(title)) return "妈妈收到一条可疑短信";
        return title;
    }

    static String body(String body) {
        if (body == null) return "";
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
        for (String w : words) b.append('“').append(w).append('”');
        b.append("等骗子常用说法");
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
