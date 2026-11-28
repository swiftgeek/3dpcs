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
D8 := $(TOOLS)/d8
KOTLINC := $(shell command -v kotlinc 2>/dev/null)
# Override KOTLIN_STDLIB if kotlinc cannot report its runtime JAR or is a custom wrapper.
KOTLIN_STDLIB ?= $(shell if [ -n "$(KOTLINC)" ]; then \
  location=$$($(KOTLINC) -e 'println(Unit::class.java.protectionDomain.codeSource.location)' 2>/dev/null | tail -n 1); \
  case "$$location" in file:*) location=$$(printf '%s' "$$location" | sed 's#^file:/*##');; esac; \
  if [ -f "$$location" ]; then printf '%s\n' "$$location"; fi; \
fi)
APK := $(BUILD)/3dpcs-unsigned.apk
RESOURCE_FILES := $(shell find $(RESOURCES) -type f 2>/dev/null)

.PHONY: all clean

all: $(APK)

$(BUILD):
	mkdir -p $(BUILD)

# Compile app classes separately; the cached stdlib dex is merged during D8's app dexing step.
$(BUILD)/app.jar: $(SOURCE) $(COMPAT_SOURCE) $(ANDROID_JAR) | $(BUILD)
	@if [ -z "$(SDK)" ]; then echo 'Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK.' >&2; exit 1; fi
	@if [ -z "$(KOTLINC)" ]; then echo 'Install a standalone Kotlin compiler and put kotlinc on PATH.' >&2; exit 1; fi
	$(KOTLINC) $(SOURCE) $(COMPAT_SOURCE) -jvm-target 1.8 -classpath $(ANDROID_JAR) -d $@

$(BUILD)/kotlin-stdlib-dex/classes.dex: $(wildcard $(KOTLIN_STDLIB)) $(ANDROID_JAR) $(D8) | $(BUILD)
	@if [ ! -f "$(KOTLIN_STDLIB)" ]; then echo 'Could not locate kotlin-stdlib.jar with kotlinc -e; set KOTLIN_STDLIB to its path.' >&2; exit 1; fi
	@if [ -z "$(TOOLS)" ]; then echo 'Android build-tools are required in the local SDK.' >&2; exit 1; fi
	rm -rf $(BUILD)/kotlin-stdlib-dex
	mkdir -p $(BUILD)/kotlin-stdlib-dex
	$(D8) --intermediate --lib $(ANDROID_JAR) --min-api 23 --output $(BUILD)/kotlin-stdlib-dex $(KOTLIN_STDLIB)

$(BUILD)/dex/classes.dex: $(BUILD)/app.jar $(BUILD)/kotlin-stdlib-dex/classes.dex $(ANDROID_JAR) $(D8)
	rm -rf $(BUILD)/dex
	mkdir -p $(BUILD)/dex
	$(D8) --lib $(ANDROID_JAR) --min-api 23 --output $(BUILD)/dex $(BUILD)/app.jar $(BUILD)/kotlin-stdlib-dex/classes.dex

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
