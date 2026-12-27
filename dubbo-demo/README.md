# Dubbo Demo

This directory contains basic Dubbo usages to help Dubbo developers with debugging and smoke test purposes. Check [dubbo-samples](https://github.com/apache/dubbo-samples) repository for more examples that showcase Dubbo's rich features.

## Brief introduction

1. **`dubbo-demo-api`**
   This demo demonstrates the basic usage of Dubbo's RPC protocol, serving as a fundamental example. It showcases how to define and implement a simple RPC service using Dubbo, how to start a server that serves at a specified port and then a consumer that consumes the service. 
2. **`dubbo-demo-springboot`**
   This demo illustrates the integration of Dubbo with Spring Boot, showing how Dubbo services can be utilized and configured within a Spring Boot application. It demonstrates how to configure and manage Dubbo services seamlessly through Spring Boot, making it ideal for developers leveraging the popular Spring Boot framework.
3. **`dubbo-demo-springboot-idl`**
   This demo focuses on showcasing how to use Dubbo with Spring Boot when IDL (Interface Definition Language) files such as Proto files are available. It illustrates how developers can work with Dubbo services defined through IDL, integrating them into a Spring Boot application.


## Spring Boot 4 Triple packaged smoke test

From the repository root with JDK 21 and Python 3:

```sh
demo=dubbo-demo/dubbo-demo-spring-boot/dubbo-demo-spring-boot4-triple
./mvnw -P spring-boot-4 -pl "$demo" -am -Dmaven.test.skip=true package
python3 "$demo/verify_packaged_triple.py"
```

The verifier runs the executable JAR in an isolated process, without a registry, and
calls a Dubbo REST-mapped Triple service on Tomcat's loopback port. It checks the HTTP
status, response media type and Spring Boot major version. This smoke test covers
Triple Servlet on HTTP/1.1; it does not cover gRPC, WebSocket or Zipkin span delivery.
