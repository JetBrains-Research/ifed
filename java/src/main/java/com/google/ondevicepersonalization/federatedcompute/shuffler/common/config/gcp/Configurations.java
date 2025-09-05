/*
 * Copyright 2024 Google LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.google.ondevicepersonalization.federatedcompute.shuffler.common.config.gcp;

import com.beust.jcommander.JCommander;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.config.gcp.GzipDecompressFilter;
import com.beust.jcommander.defaultprovider.EnvironmentVariableDefaultProvider;
import com.beust.jcommander.defaultprovider.PropertyFileDefaultProvider;
import com.google.cloud.secretmanager.v1.SecretManagerServiceClient;
import com.google.ondevicepersonalization.federatedcompute.shuffler.common.Constants;
import java.io.IOException;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.filter.CommonsRequestLoggingFilter;
import org.springframework.boot.web.servlet.FilterRegistrationBean;

/** Configuration for parameters */
@Configuration
public class Configurations {

  @Bean
  GoogleCloudArgs provideGoogleCloudArgs() {
    GoogleCloudArgs googleCloudArgs = new GoogleCloudArgs();
    var provider = new PropertyFileDefaultProvider();
    JCommander command =
        JCommander.newBuilder()
            .addObject(googleCloudArgs)
            //.defaultProvider(new EnvironmentVariableDefaultProvider(Constants.FCP_OPTS, "--/"))
            .defaultProvider(provider)
            .build();
    command.parse();
    return googleCloudArgs;
  }

  @Bean
  SecurityArgs provideSecurityArgs() {
    SecurityArgs securityArgs = new SecurityArgs();
    JCommander command =
        JCommander.newBuilder()
            .addObject(securityArgs)
            .defaultProvider(new EnvironmentVariableDefaultProvider(Constants.SECURITY_OPTS, "--/"))
            .build();
    command.parse();
    return securityArgs;
  }

  @Bean
  EncryptionArgs provideEncryptionArgs() {
    EncryptionArgs encryptionArgs = new EncryptionArgs();
    JCommander command =
        JCommander.newBuilder()
            .addObject(encryptionArgs)
            .defaultProvider(
                new EnvironmentVariableDefaultProvider(Constants.ENCRYPTION_OPTS, "--/"))
            .build();
    command.parse();
    return encryptionArgs;
  }

  @Bean
  @Qualifier("httpClient")
  CloseableHttpClient provideHttpClient() {
    return HttpClients.createDefault();
  }

  @Bean
  @org.springframework.context.annotation.Profile("gcp")
  SecretManagerServiceClient provideSecretManagerServiceClient() throws IOException {
      return SecretManagerServiceClient.create();
  }

  @Bean
  CommonsRequestLoggingFilter requestLoggingFilter() {
    CommonsRequestLoggingFilter f = new CommonsRequestLoggingFilter();
    f.setIncludeQueryString(true);
    f.setIncludeHeaders(true); // careful with sensitive data
    f.setIncludeClientInfo(true);
    f.setIncludePayload(true);
    f.setMaxPayloadLength(10_000);
    f.setAfterMessagePrefix("REQUEST DATA : ");
    // If your version exposes it, toggle detailed logging:
    // f.setEnableLoggingRequestDetails(true);
    return f;
  }

  @Bean
  public FilterRegistrationBean<GzipDecompressFilter> gzipFilter() {
    FilterRegistrationBean<GzipDecompressFilter> registrationBean = new FilterRegistrationBean<>();
    registrationBean.setFilter(new GzipDecompressFilter());
    registrationBean.setName("gzipDecompressFilter");
    registrationBean.addUrlPatterns("/*");
    registrationBean.setDispatcherTypes(jakarta.servlet.DispatcherType.REQUEST, jakarta.servlet.DispatcherType.ASYNC);
    registrationBean.setOrder(1);
    registrationBean.setMatchAfter(false);
    return registrationBean;
  }
}
