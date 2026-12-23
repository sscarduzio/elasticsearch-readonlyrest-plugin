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
package tech.beshu.ror.utils;

import scala.jdk.CollectionConverters;
import tech.beshu.ror.accesscontrol.matchers.PatternsMatcher;
import tech.beshu.ror.accesscontrol.matchers.PatternsMatcher$;
import tech.beshu.ror.utils.JavaUtils.Sets;
import tech.beshu.ror.utils.set.CovariantSet;

import java.util.Set;

public class StringPatternsMatcherJava {

  private final PatternsMatcher<String> underlyingMatcher;

  // A String matcher with the patterns, the case sensitivity and the star-in-value mode of
  // `matcher`
  public StringPatternsMatcherJava(PatternsMatcher<?> matcher) {
    this.underlyingMatcher = PatternsMatcher$.MODULE$.createLike(matcher.patterns(), matcher);
  }

  // A matcher of other patterns, with the case sensitivity and the star-in-value mode of this one
  public StringPatternsMatcherJava withPatterns(Set<String> patterns) {
    return new StringPatternsMatcherJava(
        PatternsMatcher$.MODULE$.createLike(
            CollectionConverters.IterableHasAsScala(patterns).asScala(), underlyingMatcher));
  }

  public Set<String> getPatterns() {
    return Sets.newHashSet(
        CollectionConverters.IterableHasAsJava(underlyingMatcher.patterns()).asJava());
  }

  public boolean match(String haystack) {
    return underlyingMatcher.match(haystack);
  }

  public Set<String> filter(Set<String> haystack) {
    return CollectionConverters.SetHasAsJava(
            underlyingMatcher
                .filter(CovariantSet.from(CollectionConverters.SetHasAsScala(haystack).asScala()))
                .<String>toSet())
        .asJava();
  }
}
