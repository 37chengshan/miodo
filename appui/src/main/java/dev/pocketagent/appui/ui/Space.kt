package dev.pocketagent.appui.ui

import androidx.compose.ui.unit.dp

/**
 * F9 P0: the one spacing scale and the one radius ladder. New and reworked UI takes its numbers from here instead of
 * writing dp literals (the 11-27 inventory counted 629 of them and 14 different corner radii).
 *
 * Radius follows Poki iOS's ladder (refs/poki-latest Theme and the card files): the bigger and more "floating" a
 * surface, the rounder it is.
 */
object Space {
    val xxs = 2.dp
    val xs = 4.dp
    val s = 8.dp
    val m = 12.dp
    val l = 16.dp
    val xl = 20.dp
    val xxl = 24.dp
    val x3 = 32.dp
    val x4 = 48.dp
}

object Radius {
    /** Settings icon tiles. */
    val icon = 8.dp
    /** Screenshots, tables, small pictures. */
    val image = 10.dp
    /** List rows that are their own surface (drawer rows). */
    val row = 14.dp
    /** Grouped settings cards, notes and status cards. */
    val group = 16.dp
    /** Choice cards. */
    val choice = 18.dp
    /** Content cards: the home ready card, bubbles, onboarding cards. */
    val card = 22.dp
    /** Task and handoff cards, the + menu. */
    val task = 26.dp
    /** Floating sheets and the approval card. */
    val sheet = 30.dp
}
