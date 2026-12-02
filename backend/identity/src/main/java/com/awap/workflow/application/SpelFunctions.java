package com.awap.workflow.application;

import java.util.Collection;
import java.util.Locale;

/** Whitelisted functions exposed to workflow expressions. */
public final class SpelFunctions {

  public boolean hasRole(Object value, String role) {
    return value != null && role.equalsIgnoreCase(String.valueOf(value));
  }

  public boolean hasAnyRole(Object value, String... roles) {
    if (value == null) {
      return false;
    }
    String actual = String.valueOf(value);
    for (String role : roles) {
      if (role.equalsIgnoreCase(actual)) {
        return true;
      }
    }
    return false;
  }

  public boolean matches(String input, String regex) {
    return input != null && input.matches(regex);
  }

  public int length(Object value) {
    return value == null ? 0 : String.valueOf(value).length();
  }

  public boolean isEmpty(Object value) {
    return value == null || String.valueOf(value).isEmpty();
  }

  public int size(Collection<?> collection) {
    return collection == null ? 0 : collection.size();
  }

  public String upper(Object value) {
    return value == null ? "" : String.valueOf(value).toUpperCase(Locale.ROOT);
  }

  public String lower(Object value) {
    return value == null ? "" : String.valueOf(value).toLowerCase(Locale.ROOT);
  }

  public Object coalesce(Object value, Object fallback) {
    return value != null ? value : fallback;
  }

  public Number abs(Number value) {
    if (value == null) {
      return 0;
    }
    if (value instanceof Double || value instanceof Float) {
      return Math.abs(value.doubleValue());
    }
    if (value instanceof Long) {
      return Math.abs(value.longValue());
    }
    return Math.abs(value.intValue());
  }
}
