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
APK := $(BUILD)/3dpcs-unsigned.apk

.PHONY: all clean

all: $(APK)

$(BUILD):
	mkdir -p $(BUILD)/dex $(BUILD)/apk

$(APK): $(SOURCE) $(COMPAT_SOURCE) $(MANIFEST) $(shell find $(RESOURCES) -type f) | $(BUILD)
	@if [ -z "$(SDK)" ]; then echo 'Set ANDROID_HOME or ANDROID_SDK_ROOT to your Android SDK.' >&2; exit 1; fi
	@if ! command -v kotlinc >/dev/null; then echo 'Install a standalone Kotlin compiler and put kotlinc on PATH.' >&2; exit 1; fi
	@if [ -z "$(PLATFORM)" ] || [ -z "$(TOOLS)" ]; then echo 'Android platform and build-tools are required in the local SDK.' >&2; exit 1; fi
	kotlinc $(SOURCE) $(COMPAT_SOURCE) -jvm-target 1.8 -classpath $(ANDROID_JAR) -include-runtime -d $(BUILD)/app.jar
	# The app does not use kotlin-reflect; strip it to avoid D8 trying to desugar
	# its ClassValue-based implementation on the API 23 minimum target.
	zip -dq $(BUILD)/app.jar 'kotlin/reflect/*'
	$(AAPT2) compile --dir $(RESOURCES) -o $(BUILD)/resources.zip
	$(AAPT2) link -o $(BUILD)/base.apk -I $(ANDROID_JAR) --manifest $(MANIFEST) --min-sdk-version 23 --target-sdk-version 28 $(BUILD)/resources.zip
	$(D8) --lib $(ANDROID_JAR) --min-api 23 --output $(BUILD)/dex $(BUILD)/app.jar
	rm -rf $(BUILD)/apk
	mkdir -p $(BUILD)/apk
	cd $(BUILD)/apk && unzip -q ../base.apk
	cp $(BUILD)/dex/classes.dex $(BUILD)/apk/classes.dex
	cd $(BUILD)/apk && zip -qr ../3dpcs-unsigned.apk .
	@echo 'Built $(APK)'

clean:
	rm -rf $(BUILD)
