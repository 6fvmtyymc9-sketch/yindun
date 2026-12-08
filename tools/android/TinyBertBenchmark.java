package com.yindun.guard;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Build;
import android.os.Bundle;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.util.ArrayList;
import java.util.Arrays;
import org.json.JSONObject;

public final class TinyBertBenchmark extends Instrumentation {
    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        start();
    }

    private static boolean alert(Judge.Result result) {
        return "warn".equals(result.level) || "high".equals(result.level)
                || "block".equals(result.level);
    }

    @Override public void onStart() {
        Bundle result = new Bundle();
        try {
            result.putString("summary", runBenchmark().toString());
            finish(Activity.RESULT_OK, result);
        } catch (Exception error) {
            result.putString("error", error.getMessage());
            finish(Activity.RESULT_CANCELED, result);
        }
    }

    private JSONObject runBenchmark() throws Exception {
        Context ctx = getTargetContext();
        ArrayList<JSONObject> rows = new ArrayList<>();
        try (BufferedReader input = new BufferedReader(
                new InputStreamReader(ctx.getAssets().open("benchmark.jsonl"), "UTF-8"))) {
            String line;
            while ((line = input.readLine()) != null) rows.add(new JSONObject(line));
        }
        Judge judge = Judge.get(ctx);
        boolean[] rulesOnly = new boolean[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            rulesOnly[i] = alert(judge.judgeSms(rows.get(i).getString("text"), "stranger", false));
        }

        long started = System.nanoTime();
        if (!TinyBert.warmUp(ctx)) throw new IllegalStateException(TinyBert.status());
        double loadMs = (System.nanoTime() - started) / 1e6;
        String sample = rows.get(0).getString("text");
        started = System.nanoTime();
        if (TinyBert.score(sample) < 0) throw new IllegalStateException("首次推理失败");
        double firstMs = (System.nanoTime() - started) / 1e6;
        for (int i = 0; i < 5; i++) TinyBert.score(sample);

        int[][] counts = new int[3][2];
        double[] timings = new double[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            JSONObject row = rows.get(i);
            String text = row.getString("text");
            int label = row.getBoolean("fraud") ? 0 : 1;
            started = System.nanoTime();
            float p = TinyBert.score(text);
            timings[i] = (System.nanoTime() - started) / 1e6;
            if (!(p >= 0 && p <= 1)) throw new IllegalStateException("模型未返回有效分数");
            if (rulesOnly[i]) counts[0][label]++;
            if (p >= TinyBert.threshold()) counts[1][label]++;
            if (alert(judge.judgeSms(text, "stranger", false))) counts[2][label]++;
        }
        Arrays.sort(timings);
        JSONObject summary = new JSONObject();
        String[] modes = {"rules", "tinybert", "parallel"};
        for (int i = 0; i < modes.length; i++) {
            summary.put(modes[i], new JSONObject().put("recall", counts[i][0])
                    .put("falsePositives", counts[i][1]));
        }
        int size = timings.length;
        return summary.put("n", size).put("threshold", (double) TinyBert.threshold())
                .put("loadMs", loadMs).put("firstMs", firstMs)
                .put("warmMedianMs", (timings[(size - 1) / 2] + timings[size / 2]) / 2)
                .put("warmP90Ms", timings[(int) Math.ceil(size * .9) - 1])
                .put("abi", Build.SUPPORTED_ABIS[0]).put("device", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT);
    }
}
