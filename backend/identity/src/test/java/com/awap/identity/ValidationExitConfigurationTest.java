package com.awap.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import org.junit.jupiter.api.Test;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Profile;

class ValidationExitConfigurationTest {

  @Test
  void runnerClosesTheContextOnlyUnderTheValidateProfile() throws Exception {
    ValidationExitConfiguration configuration = new ValidationExitConfiguration();
    ConfigurableApplicationContext context = mock(ConfigurableApplicationContext.class);

    ApplicationRunner runner = configuration.validationExitRunner(context);
    runner.run(null);

    verify(context).close();
    Profile profile = ValidationExitConfiguration.class.getAnnotation(Profile.class);
    assertThat(profile).isNotNull();
    assertThat(profile.value()).containsExactly("validate");
  }
}
