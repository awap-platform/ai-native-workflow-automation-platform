package com.awap.webhook.infrastructure;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.awap.common.api.AwapException;
import org.junit.jupiter.api.Test;

/** Host-normalisation and wildcard behaviour of the outbound webhook allowlist. */
class OutboundAllowlistTest {

  @Test
  void normalisesCaseAndTrailingDots() {
    OutboundAllowlist allowlist = new OutboundAllowlist("Example.COM.");

    assertThatCode(() -> allowlist.assertAllowed("https://example.com/hook"))
        .doesNotThrowAnyException();
  }

  @Test
  void normalisesIpv6LiteralBrackets() {
    OutboundAllowlist allowlist = new OutboundAllowlist("[::1]");

    assertThatCode(() -> allowlist.assertAllowed("https://[::1]/hook")).doesNotThrowAnyException();
  }

  @Test
  void matchesAnIdnEntryAgainstItsPunycodeForm() {
    OutboundAllowlist allowlist = new OutboundAllowlist("bücher.example");

    assertThatCode(() -> allowlist.assertAllowed("https://xn--bcher-kva.example/hook"))
        .doesNotThrowAnyException();
  }

  @Test
  void wildcardMatchesSubdomainsButNotTheApexOrASuffixLookalike() {
    OutboundAllowlist allowlist = new OutboundAllowlist("*.example.com");

    assertThatCode(() -> allowlist.assertAllowed("https://hooks.example.com/x"))
        .doesNotThrowAnyException();
    assertThatCode(() -> allowlist.assertAllowed("https://a.b.example.com/x"))
        .doesNotThrowAnyException();
    assertThatThrownBy(() -> allowlist.assertAllowed("https://example.com/x"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> allowlist.assertAllowed("https://badexample.com/x"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void userinfoTrickMatchesOnlyTheRealHost() {
    OutboundAllowlist allowlist = new OutboundAllowlist("allowed.example");

    assertThatThrownBy(() -> allowlist.assertAllowed("http://allowed.example@evil.example/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void rejectsMalformedHostlessAndDisabledTargets() {
    OutboundAllowlist allowlist = new OutboundAllowlist("example.com");

    assertThatThrownBy(() -> allowlist.assertAllowed("http://[bad"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> allowlist.assertAllowed("http:///hook"))
        .isInstanceOf(AwapException.class);
    assertThatThrownBy(() -> allowlist.assertAllowed("https://evil.example.net/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void deniesEverythingWhenTheAllowlistIsEmpty() {
    OutboundAllowlist allowlist = new OutboundAllowlist("");

    assertThatThrownBy(() -> allowlist.assertAllowed("https://example.com/hook"))
        .isInstanceOf(AwapException.class);
  }

  @Test
  void keepsAnOversizedLabelUnmatchable() {
    OutboundAllowlist allowlist = new OutboundAllowlist("a".repeat(64) + ".example");

    assertThatThrownBy(() -> allowlist.assertAllowed("https://example.com/hook"))
        .isInstanceOf(AwapException.class);
  }
}
