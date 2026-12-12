package com.leafdrop.ai.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.system.measureTimeMillis

class BenchmarkAndLedgerTest {
    @Test
    fun strategiesShareInitialTrialsAndOnlyUseRevealedTargets() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        val benchmark = runBenchmark(dataset, dataset.case.objectiveCols, dataset.case.maximize,
            nInit = 4, nBudget = 9, nSeeds = 2)
        val unchangedPrefix = 7
        val observedPrefix = benchmark.traces.values.flatMap { traces ->
            traces.values.flatMap { it.take(unchangedPrefix) }
        }.toSet()
        assertTrue(observedPrefix.size < dataset.rows.size)
        val perturbed = dataset.copy(rows = dataset.rows.mapIndexed { index, row ->
            if (index in observedPrefix) row else row.copy(objectives = row.objectives.toMutableMap().apply {
                put("contact_angle_deg", 0.2)
                put(dataset.case.primaryRetentionCol, 10.0)
            })
        })
        val repeated = runBenchmark(perturbed, dataset.case.objectiveCols, dataset.case.maximize,
            nInit = 4, nBudget = 9, nSeeds = 2)

        assertEquals(benchmark.initialIndices, repeated.initialIndices)
        benchmark.traces.forEach { (seed, traces) ->
            assertEquals(STRATEGIES, traces.keys.toList())
            traces.forEach { (strategy, selection) ->
                assertEquals(benchmark.initialIndices.getValue(seed), selection.take(benchmark.nInit))
                assertEquals(selection.size, selection.toSet().size)
                assertEquals(selection.take(unchangedPrefix), repeated.traces.getValue(seed).getValue(strategy).take(unchangedPrefix))
            }
        }
        assertTrue(benchmark.fullPoolHypervolume != repeated.fullPoolHypervolume)
    }

    @Test
    fun defaultEightSeedBacktestProducesCompleteConvergenceAndSummary() {
        val dataset = loadBuiltinDataset("apple_leaf_microcapsule")
        val objectives = dataset.case.objectiveCols
        var result: BenchmarkResult
        val elapsed = measureTimeMillis {
            result = runBenchmark(dataset, objectives, objectives.map(dataset.case.objectiveDirections::getValue))
        }
        println("默认八种子四策略回测耗时 ${elapsed} ms")
        assertEquals(8, result.traces.size)
        assertEquals(3, result.referencePoint.size)
        assertEquals(0.90 * result.fullPoolHypervolume, result.targetHypervolume, 1e-12)
        assertEquals(STRATEGIES, result.curves.keys.toList())
        assertEquals(STRATEGIES, result.summary.keys.toList())
        for (strategy in STRATEGIES) {
            val curve = result.curves.getValue(strategy)
            assertEquals((4..16).toList(), curve.map { it.step })
            assertTrue(curve.zipWithNext().all { (a, b) ->
                a.hvMean <= b.hvMean + 1e-12 && a.minAngleMean >= b.minAngleMean - 1e-12 &&
                    a.bestRetentionMean <= b.bestRetentionMean + 1e-12
            })
            assertTrue(curve.all { it.hvStd >= 0.0 && it.minAngleStd >= 0.0 && it.bestRetentionStd >= 0.0 })
            val summary = result.summary.getValue(strategy)
            assertEquals(curve.last().hvMean, summary.finalHvMean, 0.0)
            assertEquals(curve.last().minAngleMean, summary.finalMinAngleMean, 0.0)
            assertEquals(curve.last().bestRetentionMean, summary.finalBestRetentionMean, 0.0)
            assertTrue(summary.reachRatePct in 0.0..100.0 && summary.censoredMeanRounds in 4.0..17.0)
            assertTrue(listOf(summary.experimentReductionPct, summary.hypervolumeGainPct, summary.angleReductionPct)
                .all { it?.isFinite() == true })
        }
        val random = result.summary.getValue(STRATEGIES.last())
        assertEquals(0.0, random.experimentReductionPct!!, 0.0)
        assertEquals(0.0, random.hypervolumeGainPct!!, 0.0)
        assertEquals(0.0, random.angleReductionPct!!, 0.0)
    }

    @Test
    fun benchmarkRejectsInvalidBudgetAndTargets() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        assertThrows(IllegalArgumentException::class.java) {
            runBenchmark(dataset, dataset.case.objectiveCols, dataset.case.maximize, nInit = 1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            runBenchmark(dataset, listOf("contact_angle_deg", "不存在"), listOf(false, true))
        }
    }

    @Test
    fun equivalentDepositionBalancesReductionAndAnnualCosts() {
        val ledger = fieldReductionLedger(10000.0, 4, 20.0, 25.0, 50.0, 500.0)
        assertEquals(50.0, ledger.reductionRatioPct, 0.0)
        assertEquals(10.0, ledger.optimizedAiGPerMu, 0.0)
        assertEquals(20.0 * 0.25, ledger.optimizedAiGPerMu * 0.5, 0.0)
        assertEquals(80.0, ledger.baselineAnnualAiGPerMu, 0.0)
        assertEquals(40.0, ledger.annualAiSavedGPerMu, 0.0)
        assertEquals(400.0, ledger.annualAiSavedTotalKg, 0.0)
        assertEquals(400.0, ledger.annualEnvLossReductionKgPer10kMu, 0.0)
        assertEquals(20.0, ledger.aiCostSavedCnyPerMu, 0.0)
        assertEquals(2.8, ledger.adjuvantDeltaCnyPerMu, 1e-12)
        assertEquals(17.2, ledger.netSavingsCnyPerMu, 1e-12)
        assertEquals(17.2, ledger.totalAnnualNetSavingsWan, 1e-12)
        val increased = fieldReductionLedger(10000.0, 4, 20.0, 50.0, 25.0, 500.0)
        assertEquals(-100.0, increased.reductionRatioPct, 0.0)
        assertEquals(increased.annualAiSavedTotalKg, increased.annualEnvLossReductionKgPer10kMu, 0.0)
        val noSprays = fieldReductionLedger(15.0, 0, 20.0, 25.0, 50.0, 500.0)
        assertEquals(0.0, noSprays.totalAnnualNetSavingsWan, 0.0)
    }

    @Test
    fun ledgerRejectsNonfiniteOutOfRangeAndOverflowingInputs() {
        for (retention in listOf(0.0, 100.01, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) {
                fieldReductionLedger(100.0, 4, 20.0, retention, 50.0, 500.0)
            }
            assertThrows(IllegalArgumentException::class.java) {
                fieldReductionLedger(100.0, 4, 20.0, 25.0, retention, 500.0)
            }
        }
        assertThrows(IllegalArgumentException::class.java) {
            fieldReductionLedger(0.0, 4, 20.0, 25.0, 50.0, 500.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            fieldReductionLedger(100.0, -1, 20.0, 25.0, 50.0, 500.0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            fieldReductionLedger(100.0, 4, Double.MAX_VALUE, 25.0, 50.0, 500.0)
        }
    }
}
