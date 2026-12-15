package com.lambda.investing.algorithmic_trading.factor_investing;

import org.junit.Test;

import static org.junit.Assert.*;

public class WeightToleranceTest {

    @Test
    public void oneStepChangeEqualToToleranceIsNotSkipped() {
        double[][] pairs = {{0.08, 0.09}, {0.09, 0.08}, {-0.05, -0.06}, {0.05, 0.06}, {0.06, 0.05}, {-0.07, -0.08}, {-0.05, -0.04}};
        for (double[] p : pairs) {
            assertFalse(p[0] + "->" + p[1], AbstractFactorInvestingAlgorithm.isWeightChangeBelowTolerance(p[1], p[0], 0.01));
        }
    }

    @Test
    public void smallerChangeIsSkippedAndZeroToleranceNeverSkips() {
        assertTrue(AbstractFactorInvestingAlgorithm.isWeightChangeBelowTolerance(0.09, 0.09, 0.01));
        assertTrue(AbstractFactorInvestingAlgorithm.isWeightChangeBelowTolerance(0.095, 0.09, 0.01));
        assertFalse(AbstractFactorInvestingAlgorithm.isWeightChangeBelowTolerance(0.09, 0.09, 0.0));
    }

    @Test
    public void roundingIsNoiseFree() {
        assertEquals(0.08, AbstractFactorInvestingAlgorithm.roundWeight(0.085), 0.0);
        assertEquals(0.08, AbstractFactorInvestingAlgorithm.roundWeight(0.08499999999999998), 0.0);
        assertEquals(0.01, AbstractFactorInvestingAlgorithm.roundWeight(0.014999999999999996), 0.0);
        assertEquals(0.08, AbstractFactorInvestingAlgorithm.roundWeight(0.0849), 0.0);
        assertEquals(0.09, AbstractFactorInvestingAlgorithm.roundWeight(0.0851), 0.0);
    }

    @Test
    public void halfStepsRoundSymmetricallyTowardZero() {
        double[] halves = {0.005, 0.015, 0.045, 0.065, 0.085};
        for (double h : halves) {
            assertEquals(0.0, AbstractFactorInvestingAlgorithm.roundWeight(h)
                    + AbstractFactorInvestingAlgorithm.roundWeight(-h), 1E-12);
        }
        assertEquals(0.0, AbstractFactorInvestingAlgorithm.roundWeight(-0.005), 0.0);
        assertTrue(1 / AbstractFactorInvestingAlgorithm.roundWeight(-0.005) > 0);
    }
}
