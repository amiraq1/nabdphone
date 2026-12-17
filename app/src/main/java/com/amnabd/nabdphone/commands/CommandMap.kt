package com.amnabd.nabdphone.commands

import com.amnabd.nabdphone.ScrollDirection

/** A screen is recognised when every anchor is present: a node with this resource id, or with any of these texts. */
data class Anchor(val resourceId: String?, val texts: List<String>)

data class MapElement(
    val id: String,
    val resourceId: String?,
    val semanticType: String,
    /** Arabic and English labels; matched against a node's text or content description. */
    val aliases: List<String>,
    /** Last-resort position (x, y in 0..1). Used only when the map's layout direction matches the screen. */
    val relativeCenter: Pair<Double, Double>?
)

data class MapScreen(val id: String, val anchors: List<Anchor>, val elements: Map<String, MapElement>)

enum class StepKind { LAUNCH, TAP, TYPE, SCROLL, WAIT }

data class Step(
    val kind: StepKind,
    /** Screen the step expects to start on. When absent the current screen is identified from the anchors. */
    val screen: String?,
    val element: String?,
    val packageName: String?,
    /** TYPE: name of the run parameter whose value is typed (never logged). */
    val param: String?,
    /** TYPE: fixed text instead of a parameter. */
    val literal: String?,
    val direction: ScrollDirection?,
    val ms: Int?,
    val expectedScreen: String?,
    val timeoutMs: Int
)

enum class OpType { NAV, ACT }

data class Operation(
    val id: String,
    val descriptionAr: String,
    val type: OpType,
    /** Always true for ACT; the parser rejects a map that says otherwise. */
    val requiresApproval: Boolean,
    val params: List<String>,
    val steps: List<Step>
) {
    /** True when the operation contains a LAUNCH or TYPE step: the ones that could change state or content. */
    fun hasLaunchOrTypeStep(): Boolean = steps.any { it.kind == StepKind.LAUNCH || it.kind == StepKind.TYPE }
}

data class CommandMap(
    val schemaVersion: Int,
    val mapVersion: String,
    val packageName: String,
    val targetVersionCodes: List<Long>,
    val layoutRtl: Boolean,
    val screens: Map<String, MapScreen>,
    val operations: List<Operation>
) {
    /** Fail closed: an unknown installed version, or one the map does not list, is a mismatch. */
    fun versionMismatch(installedVersionCode: Long?): Boolean =
        installedVersionCode == null || installedVersionCode !in targetVersionCodes

    fun operation(id: String): Operation? = operations.firstOrNull { it.id == id }

    companion object { const val SUPPORTED_SCHEMA = 1 }
}