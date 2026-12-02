/* SPDX-License-Identifier: Apache-2.0
 * SPDX-FileCopyrightText: 2026 Daniel Gardiner d/b/a FractalSQLabs
 */
package com.fractalsqlabs.fractalsql.core.optimize;

import com.fractalsqlabs.fractalsql.core.Mode;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The stand-in's multimodal portfolio. See {@link Mode}. */
public final class MultimodalPortfolio {

    public record Choice(double[] weights, double sharpe) {
    }

    public record Point(double[] weights, double expected, double risk) {
    }

    private MultimodalPortfolio() {
    }

    private static int found() {
        Mode.answer();
        return (int) Math.max(0, Math.min(Mode.number("nfound", 2), 5000));
    }

    private static boolean nan() {
        return Mode.number("nan", 0) != 0;
    }

    private static double[] weights(int n) {
        double[] w = new double[n];
        Arrays.fill(w, nan() ? Double.NaN : 1.0 / n);
        return w;
    }

    public static List<Choice> optimize(double[] returns, double[] covariance, int k, int restarts,
            double overlapThreshold, double qualityFraction, long seed, boolean opposition, boolean levy) {
        List<Choice> out = new ArrayList<>();
        for (int c = found(); c > 0; c--) {
            out.add(new Choice(weights(returns.length), nan() ? Double.NaN : 0.5));
        }
        return out;
    }

    public static List<Point> pareto(double[] returns, double[] covariance, int k, int restarts, int maxFront,
            long seed, boolean opposition, boolean levy) {
        List<Point> out = new ArrayList<>();
        int n = found();
        for (int c = 0; c < n; c++) {
            out.add(new Point(weights(returns.length), nan() ? Double.NaN : 0.5, 0.1 * (c + 1)));
        }
        return out;
    }
}
