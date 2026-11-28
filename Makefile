SDK := $(if $(ANDROID_HOME),$(ANDROID_HOME),$(ANDROID_SDK_ROOT))
SOURCE := app/src/main/java/dev/swiftgeek/3dpcs/MainActivity.kt
COMPAT_SOURCE := app/src/main/java/dev/swiftgeek/3dpcs/AndroidCompat.kt
MANIFEST := app/src/main/AndroidManifest.xml
RESOURCES := app/src/main/res
BUILD := build
PLATFORM := $(shell find "$(SDK)/platforms" -mindepth 1 -maxdepth 1 -type d -name 'android-*' 2>/dev/null | sort -V | tail -n 1)
TOOLS := $(shell find "$(SDK)/build-tools" -mindepth 1 -maxdepth 1 -type d 2>/dev/null | sort -V | tail -n 1)
ANDROID_JAR := $(PLATFORM)/android.jar
AAPT2 := $(TOOLS)/aapt2
R8_JAR := $(TOOLS)/lib/d8.jar
KOTLINC := $(shell command -v kotlinc 2>/dev/null)
KOTLIN_STDLIB ?=
APK := $(BUILD)/3dpcs-unsigned.apk
RESOURCE_FILES := $(shell find $(RESOURCES) -type f 2>/dev/null)

.PHONY: all clean

all: $(APK)

$(BUILD):
	mkdir -p $(BUILD)

$(BUILD)/app.jar: $(SOURCE) $(COMPAT_SOURCE) $(ANDROID_JAR) | $(BUILD)
	@if [ -z "$(SDK)" ]; then echo 'Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK.' >&2; exit 1; fi
	@if [ -z "$(KOTLINC)" ]; then echo 'Install a standalone Kotlin compiler and put kotlinc on PATH.' >&2; exit 1; fi
	$(KOTLINC) $(SOURCE) $(COMPAT_SOURCE) -jvm-target 1.8 -classpath $(ANDROID_JAR) -d $@

# Resolve Kotlin's runtime only when the path cache is missing or kotlinc changes.
$(BUILD)/kotlin-stdlib.path: $(KOTLINC) | $(BUILD)
	@if [ -n "$(KOTLIN_STDLIB)" ]; then printf '%s\n' '$(KOTLIN_STDLIB)' > $@; \
	elif [ -n "$(KOTLINC)" ]; then $(KOTLINC) -e 'println(java.io.File(Unit::class.java.protectionDomain.codeSource.location.toURI()).path)' > $@ 2>/dev/null || { rm -f $@; echo 'Could not locate Kotlin runtime with kotlinc -e; set KOTLIN_STDLIB to kotlin-stdlib.jar.' >&2; exit 1; }; \
	else echo 'Install kotlinc or set KOTLIN_STDLIB to kotlin-stdlib.jar.' >&2; exit 1; fi
	@test -f "$$(cat $@)" || { echo "Kotlin runtime JAR not found: $$(cat $@). Set KOTLIN_STDLIB to its path." >&2; rm -f $@; exit 1; }

# R8 optimizes/shrinks the app and Kotlin runtime together; the manifest Activity is kept by the rules file.
$(BUILD)/dex/classes.dex: $(BUILD)/app.jar $(BUILD)/kotlin-stdlib.path proguard-rules.pro $(ANDROID_JAR) $(R8_JAR)
	@if [ ! -f "$(R8_JAR)" ]; then echo 'R8 is missing from Android build-tools (expected $(R8_JAR)).' >&2; exit 1; fi
	rm -rf $(BUILD)/dex
	mkdir -p $(BUILD)/dex
	java -cp $(R8_JAR) com.android.tools.r8.R8 --release --lib $(ANDROID_JAR) --min-api 23 --pg-conf proguard-rules.pro --output $(BUILD)/dex $(BUILD)/app.jar "$$(cat $(BUILD)/kotlin-stdlib.path)"

$(BUILD)/resources.zip: $(RESOURCE_FILES) | $(BUILD)
	@if [ -z "$(TOOLS)" ]; then echo 'Android build-tools are required in the local SDK.' >&2; exit 1; fi
	$(AAPT2) compile --dir $(RESOURCES) -o $@

$(BUILD)/base.apk: $(MANIFEST) $(BUILD)/resources.zip $(ANDROID_JAR) $(AAPT2)
	$(AAPT2) link -o $@ -I $(ANDROID_JAR) --manifest $(MANIFEST) --min-sdk-version 23 --target-sdk-version 28 $(BUILD)/resources.zip

$(APK): $(BUILD)/base.apk $(BUILD)/dex/classes.dex
	rm -rf $(BUILD)/apk
	mkdir -p $(BUILD)/apk
	cd $(BUILD)/apk && unzip -q ../base.apk
	cp $(BUILD)/dex/classes.dex $(BUILD)/apk/classes.dex
	cd $(BUILD)/apk && zip -qr ../3dpcs-unsigned.apk .
	@echo 'Built $(APK)'

clean:
	rm -rf $(BUILD)
