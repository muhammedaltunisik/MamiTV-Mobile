package com.nuvio.app.live

internal fun zapTarget(current: Int, delta: Int, count: Int, favorites: List<Int>): Int {
    if (favorites.isEmpty()) return (current + delta).mod(count)
    val position = favorites.indexOf(current)
    return if (position < 0) favorites.first() else favorites[(position + delta).mod(favorites.size)]
}
