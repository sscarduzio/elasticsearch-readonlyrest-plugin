/*
 *    This file is part of ReadonlyREST.
 *
 *    ReadonlyREST is free software: you can redistribute it and/or modify
 *    it under the terms of the GNU General Public License as published by
 *    the Free Software Foundation, either version 3 of the License, or
 *    (at your option) any later version.
 *
 *    ReadonlyREST is distributed in the hope that it will be useful,
 *    but WITHOUT ANY WARRANTY; without even the implied warranty of
 *    MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *    GNU General Public License for more details.
 *
 *    You should have received a copy of the GNU General Public License
 *    along with ReadonlyREST.  If not, see http://www.gnu.org/licenses/
 */
package tech.beshu.ror.accesscontrol.matchers

import scala.annotation.tailrec

// A glob without regex. `*` matches any characters. `questionMark` says what `?` matches.
// Every other character matches only itself, case-sensitively.
// The value can come from the request, so matching does not backtrack: it finds each text piece between two `*`
// at its first position, from left to right. The time is linear in the value length.
final class WildcardPattern private (pattern: String, questionMark: WildcardPattern.QuestionMark) {

  import WildcardPattern.Piece

  private val pieces: Array[Piece] =
    pattern.split("\\*", -1).map(new Piece(_, questionMark))
  private val prefix: Piece = pieces.head
  private val suffix: Piece = pieces.last
  private val infixes: Array[Piece] = pieces.slice(1, pieces.length - 1)

  def matches(value: String): Boolean =
    if (pieces.length == 1) {
      value.length == prefix.length && prefix.isAt(value, 0)
    } else {
      val end = value.length - suffix.length
      prefix.length <= end && prefix.isAt(value, 0) && suffix.isAt(value, end) &&
      infixesInOrder(value, 0, prefix.length, end)
    }

  @tailrec
  private def infixesInOrder(value: String, infixIndex: Int, from: Int, end: Int): Boolean =
    if (infixIndex == infixes.length) true
    else {
      val infix = infixes(infixIndex)
      val index = infix.firstIndexIn(value, from, end - infix.length)
      index >= 0 && infixesInOrder(value, infixIndex + 1, index + infix.length, end)
    }

}

object WildcardPattern {

  def apply(pattern: String, questionMark: QuestionMark): WildcardPattern = new WildcardPattern(pattern, questionMark)

  enum QuestionMark {
    // `?` matches only itself
    case PlainChar
    // `?` matches any one character
    case AnyChar
    // `?` matches any one character but `*`. So when the value is a pattern, a match covers each name of the value.
    case AnyCharExceptStar
  }

  // Text between two `*`.
  private final class Piece(text: String, questionMark: QuestionMark) {

    val length: Int = text.length

    private val hasSingleCharWildcard = questionMark != QuestionMark.PlainChar && text.indexOf('?') >= 0

    def isAt(value: String, offset: Int): Boolean =
      if (!hasSingleCharWildcard) value.startsWith(text, offset)
      else {
        var i = 0
        while (i < length && charMatches(text.charAt(i), value.charAt(offset + i))) i += 1
        i == length
      }

    private def charMatches(patternChar: Char, valueChar: Char): Boolean =
      if (patternChar == '?') questionMark == QuestionMark.AnyChar || valueChar != '*'
      else patternChar == valueChar

    // The first index in [from, last] where the piece is, or -1.
    def firstIndexIn(value: String, from: Int, last: Int): Int = {
      val index =
        if (!hasSingleCharWildcard) value.indexOf(text, from)
        else {
          var i = from
          while (i <= last && !isAt(value, i)) i += 1
          i
        }
      if (index <= last) index else -1
    }

  }

}
