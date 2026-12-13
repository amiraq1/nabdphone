package com.amnabd.nabdphone

object PackageList {
    // Android package identifiers, separated by commas or line breaks.
    private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
    fun parse(input: String): List<String> = input.split(',', '\n', '\r')
        .map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    fun invalid(packages: List<String>): List<String> = packages.filterNot { packagePattern.matches(it) }
}
