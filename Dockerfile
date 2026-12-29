# Build container for Suear Ear Scope (Android).
# Mirrors what .github/workflows/build.yml does, but locally:
# JDK 17 + Android SDK (platform 34) + Gradle 8.x.
#
# Build the image:   docker build -t suear-builder .
# Run a debug build: docker run --rm -v ${PWD}:/workspace suear-builder
# Run a release build (signed): mount your keystore and set the
# RELEASE_* env vars, same as the CI workflow does.

FROM eclipse-temurin:17-jdk

ENV ANDROID_HOME=/opt/android-sdk
ENV PATH=$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools

# Android SDK command-line tools + platform/build-tools matching
# compileSdk = 34 in app/build.gradle.kts
RUN apt-get update && apt-get install -y --no-install-recommends wget unzip && \
    mkdir -p $ANDROID_HOME/cmdline-tools && \
    wget -q https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip -O /tmp/cmdtools.zip && \
    unzip -q /tmp/cmdtools.zip -d $ANDROID_HOME/cmdline-tools && \
    mv $ANDROID_HOME/cmdline-tools/cmdline-tools $ANDROID_HOME/cmdline-tools/latest && \
    rm /tmp/cmdtools.zip && \
    yes | sdkmanager --licenses > /dev/null && \
    sdkmanager "platform-tools" "platforms;android-34" "build-tools;34.0.0"

# Gradle 8.7 - the version AGP 8.5.2 requires (Gradle 8.6+).
ENV GRADLE_VERSION=8.7
RUN wget -q https://services.gradle.org/distributions/gradle-${GRADLE_VERSION}-bin.zip -O /tmp/gradle.zip && \
    unzip -q /tmp/gradle.zip -d /opt && \
    rm /tmp/gradle.zip && \
    ln -s /opt/gradle-${GRADLE_VERSION} /opt/gradle

ENV PATH=$PATH:/opt/gradle/bin

WORKDIR /workspace

# Default command: debug build. Override with e.g.
#   docker run --rm -v ${PWD}:/workspace suear-builder gradle assembleRelease --no-daemon
CMD ["gradle", "assembleDebug", "--no-daemon"]