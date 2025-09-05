// Copyright 2023 Google LLC
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//      http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.
//
////////////////////////////////////////////////////////////////////////////////

package com.google.ondevicepersonalization.federatedcompute.shuffler.taskassignment;

import com.google.ondevicepersonalization.federatedcompute.shuffler.common.Constants;
import java.time.InstantSource;
import java.util.Arrays;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.converter.protobuf.ProtobufHttpMessageConverter;

/** The main application to launch Task assignment service. */
@Configuration
@EnableAutoConfiguration
@ComponentScan({
  "com.google.ondevicepersonalization.federatedcompute.shuffler.taskassignment",
  "com.google.ondevicepersonalization.federatedcompute.shuffler.common"
})
public class TaskAssignmentApplication {

  /**
   * Entry point for the Task Assignment application. This method initializes the Spring context
   * with a custom configuration file and starts the application.
   *
   * @param args Command-line arguments passed to the application
   */
  public static void main(String[] args) {
    // Change the config name from "application.properties" to "taskassignment.properties".
    //System.setProperty(Constants.SPRING_CONFIG_NAME, "taskassignment");
    // ytodo: change on prod
    System.setProperty(Constants.SPRING_CONFIG_NAME, "taskassignment.test");

    // Starts application.
    SpringApplication app = new SpringApplication(TaskAssignmentApplication.class);
    app.run(args);
  }

  @Bean
  ProtobufHttpMessageConverter protobufHttpMessageConverter() {
    return new ProtobufHttpMessageConverter();
  }

  @Bean
  InstantSource provideTimeSource() {
    return InstantSource.system();
  }
}
