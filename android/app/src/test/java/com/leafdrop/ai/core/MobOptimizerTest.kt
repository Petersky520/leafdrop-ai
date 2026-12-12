package com.leafdrop.ai.core

import java.util.Random
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class MobOptimizerTest {
    @Test
    fun `Pareto retains tied points and respects both optimization directions`() {
        val points = arrayOf(
            doubleArrayOf(3.0, 9.0), doubleArrayOf(3.0, 9.0), doubleArrayOf(2.0, 5.0),
            doubleArrayOf(3.1, 8.9), doubleArrayOf(4.0, 10.0)
        )
        assertArrayEquals(booleanArrayOf(true, true, true, false, true), computeParetoMask(points, listOf(false, true)))
        assertEquals(0, computeParetoMask(emptyArray(), listOf(false, false)).size)
        assertThrows(IllegalArgumentException::class.java) { computeParetoMask(points, listOf(false)) }
        assertThrows(IllegalArgumentException::class.java) {
            computeParetoMask(arrayOf(doubleArrayOf(2.0, Double.NaN)), listOf(false, true))
        }
    }

    @Test
    fun `2D and 3D hypervolumes and individual gains are exact`() {
        val ref2 = doubleArrayOf(4.0, 4.0)
        val observed2 = arrayOf(doubleArrayOf(1.0, 3.0), doubleArrayOf(2.0, 2.0), doubleArrayOf(3.0, 1.0), doubleArrayOf(4.0, -5.0))
        assertEquals(6.0, computeHypervolume(observed2, ref2), 1e-12)
        val sample2 = arrayOf(doubleArrayOf(0.0, 2.0), doubleArrayOf(3.0, 2.0), doubleArrayOf(4.0, 2.0))
        assertArrayEquals(doubleArrayOf(3.0, 0.0, 0.0), hypervolumeGain(sample2, observed2, ref2), 1e-12)

        val ref3 = doubleArrayOf(4.0, 4.0, 4.0)
        val observed3 = arrayOf(doubleArrayOf(1.0, 2.0, 3.0), doubleArrayOf(2.0, 1.0, 2.0), doubleArrayOf(2.0, 2.0, 1.0))
        val sample3 = arrayOf(doubleArrayOf(0.0, 3.0, 2.0), doubleArrayOf(2.0, 3.0, 3.0), doubleArrayOf(4.0, 1.0, 1.0))
        assertEquals(18.0, computeHypervolume(observed3, ref3), 1e-12)
        assertArrayEquals(doubleArrayOf(3.0, 0.0, 0.0), hypervolumeGain(sample3, observed3, ref3), 1e-12)
        assertEquals(0.0, computeHypervolume(emptyArray(), ref3), 1e-12)
        assertEquals(54.0, hypervolumeGain(arrayOf(doubleArrayOf(-2.0, 1.0, 1.0)), emptyArray(), ref3)[0], 1e-12)

        val rng = Random(88)
        for (dimension in 2..3) {
            val reference = DoubleArray(dimension) { 1.0 }
            repeat(30) {
                val observed = Array(12) { DoubleArray(dimension) { rng.nextInt(13) / 10.0 } }
                val samples = Array(6) { DoubleArray(dimension) { rng.nextInt(13) / 10.0 } }
                val base = computeHypervolume(observed, reference)
                val gains = hypervolumeGain(samples, observed, reference)
                samples.forEachIndexed { index, point ->
                    val difference = computeHypervolume(observed + point, reference) - base
                    assertEquals(difference, gains[index], 1e-12)
                }
            }
        }
    }

    @Test
    fun `feature coordinates use aliases and distances mix scaled continuous and categorical factors`() {
        val space = FeatureSpace(listOf(FeatureSpec.Categorical("material", listOf("APG-0810", "np_10", "lab blend")),
            FeatureSpec.Continuous("dose", 0.0, 2.0)))
        val rows = listOf(
            mapOf("material" to "ＡＰＧ－０８１０", "dose" to 1.0),
            mapOf("material" to "apg_0810", "dose" to 1.5),
            mapOf("material" to "lab blend", "dose" to 1.0)
        )
        val values = space.encode(rows)
        assertArrayEquals(doubleArrayOf(14.5, 28.5, 780.0, 1.8, 0.0, 1.0), values[0], 1e-12)
        assertArrayEquals(doubleArrayOf(13.9, 30.15, 415.0, 5.2, 1.0, 1.0), values[2], 1e-12)
        val coordinates = space.designCoordinates(rows)
        val distances = space.distances(coordinates, coordinates)
        assertEquals(.25, distances[0][1], 1e-12)
        assertEquals(1.0, distances[0][2], 1e-12)
        assertArrayEquals(doubleArrayOf(0.0, 1.0), space.factorDifferences(coordinates, coordinates[0])[2], 1e-12)

        val allowed = mapOf("material" to listOf("ＡＰＧ－０８１０"))
        val pool = space.candidatePool(rows, booleanArrayOf(true, false, false), Random(71), allowed)
        assertEquals(pool, space.candidatePool(rows, booleanArrayOf(true, false, false), Random(71), allowed))
        assertTrue(pool.all { it["material"] == "APG-0810" && (it["dose"] as Double) in 0.0..2.0 })
        val strata = pool.take(1536).map { ((it["dose"] as Double) / 2.0 * 1536).toInt() }
        assertEquals((0 until 1536).toSet(), strata.toSet())
        assertThrows(IllegalArgumentException::class.java) { space.encode(listOf(mapOf("material" to "np_10", "dose" to 3.0))) }

        val fixedSpace = FeatureSpace(listOf(FeatureSpec.Continuous("dose", 1.0, 1.0),
            FeatureSpec.Categorical("material", listOf("NP-10", "APG-0810"))))
        assertEquals(listOf(mapOf("dose" to 1.0, "material" to "APG-0810")),
            fixedSpace.candidatePool(emptyList(), booleanArrayOf(), allowedChoices = allowed))
    }

    @Test
    fun `Gaussian process learns smooth targets and keeps duplicate observations numerically stable`() {
        val x = Array(15) { doubleArrayOf(it / 14.0) }
        val y = DoubleArray(x.size) { 40.0 + 8.0 * sin(x[it][0] * 4.0) }
        val gp = GaussianProcessRegressor()
        assertThrows(IllegalStateException::class.java) { gp.predict(x) }
        gp.fit(x + x[4], y + y[4])
        val positions = arrayOf(doubleArrayOf(.07), doubleArrayOf(.35), doubleArrayOf(.92), doubleArrayOf(3.0))
        val (mean, std) = gp.predict(positions)
        for (index in 0..2) assertEquals(40.0 + 8.0 * sin(positions[index][0] * 4.0), mean[index], .12)
        assertTrue(std.all { it.isFinite() && it > 0.0 })
        assertTrue(std.last() > 3 * std[1])
        assertTrue(gp.logMarginalLikelihood.isFinite())
        assertTrue(gp.kernelParameters.all { it.isFinite() && it > 0.0 })

        val constant = GaussianProcessRegressor(normalizeY = true).fit(x, DoubleArray(x.size) { 25.0 })
        assertArrayEquals(DoubleArray(positions.size) { 25.0 }, constant.predictMean(positions), 1e-12)
    }

    @Test
    fun `three objective EHVI and two objective ParEGO suggest diverse allowed batches`() {
        val dataset = loadBuiltinDataset("wheat_wax_nanoemulsion")
        for ((method, targetCount) in listOf("ehvi_mc" to 3, "parego" to 2)) {
            val goals = dataset.case.objectiveCols.take(targetCount)
            val directions = dataset.case.maximize.take(targetCount)
            val optimizer = MultiObjectiveBayesianOptimizer(dataset.case.featureSpecs, goals, directions, method, randomState = 12)
            val result = optimizer.suggest(dataset, batchSize = 3, autoExcludeHighRisk = true, allowSilicone = false,
                manualExcludedCategories = setOf("茶皂苷"))
            assertEquals(dataset.rows.size, result.paretoMask.size)
            assertEquals(targetCount, result.referencePoint.size)
            assertTrue(result.hypervolume > 0.0)
            assertEquals(3, result.recommendations.map { it.params }.distinct().size)
            for (rec in result.recommendations) {
                val material = rec.params.getValue(dataset.case.categoricalCol) as String
                assertFalse(isHighRiskAdjuvant(material))
                assertFalse(getAdjuvant(material)?.key in setOf("trisiloxane_silwet", "tea_saponin"))
                assertEquals(goals.toSet(), rec.predMean.keys)
                assertTrue(rec.predMean.values.all(Double::isFinite))
                assertTrue(rec.predStd.values.all { it.isFinite() && it >= 0.0 })
                assertTrue(rec.acqScore.isFinite() && rec.acqScore >= 0.0)
                assertTrue(rec.improvesPareto in 0.0..1.0)
            }
            val coordinates = optimizer.space.designCoordinates(result.recommendations.map { it.params })
            val history = optimizer.space.designCoordinates(dataset.rows.map { it.params })
            optimizer.space.distances(coordinates, history).forEach { distances -> assertTrue(distances.min() >= .035) }
            optimizer.space.distances(coordinates, coordinates).forEachIndexed { row, distances ->
                distances.forEachIndexed { column, distance -> if (row != column) assertTrue(distance >= .10) }
            }
            assertEquals(goals.toSet(), result.featureImportance.keys)
            for (weights in result.featureImportance.values) {
                assertEquals(dataset.case.featureSpecs.map { it.name }.toSet(), weights.keys)
                assertTrue(weights.values.all { it in 0.0..1.0 })
                assertEquals(1.0, weights.values.sum(), 1e-12)
            }
            val surface = optimizer.predictSurface("adjuvant_pct", "oil_phase_pct", mapOf("adjuvant_type" to "APG-0810"), goals.first())
            assertEquals(25, surface.x.size)
            assertEquals(25, surface.y.size)
            assertEquals(25, surface.z.size)
            assertTrue(surface.z.all { it.size == 25 && it.all(Double::isFinite) })
            assertTrue(surface.z.flatten().distinct().size > 1)
            assertEquals(.10, surface.x.first(), 1e-12)
            assertEquals(.95, surface.x.last(), 1e-12)
            assertThrows(IllegalArgumentException::class.java) { optimizer.suggest(dataset, batchSize = 6) }
            assertThrows(IllegalArgumentException::class.java) {
                optimizer.suggest(dataset, allowedChoices = mapOf("adjuvant_type" to listOf("NP-10")))
            }
            assertThrows(IllegalArgumentException::class.java) {
                optimizer.suggest(dataset, allowSilicone = false, allowedChoices = mapOf("adjuvant_type" to listOf("Silwet")))
            }
        }
    }
}
