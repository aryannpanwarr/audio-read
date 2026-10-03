import React from 'react';
import {FlatList, StyleSheet, View} from 'react-native';
import {Divider, IconButton, List, Modal, Portal, RadioButton, Text, useTheme} from 'react-native-paper';
import {useSafeAreaInsets} from 'react-native-safe-area-context';

export type TtsVoice = {
  name: string;
  locale: string;
  quality: number;
  label?: string;
  requiresNetwork?: boolean;
  isLocal?: boolean;
};

type VoicePickerProps = {
  visible: boolean;
  voices: TtsVoice[];
  selectedIndex: number;
  /** The bundled neural voice (Kokoro), listed above the device voices. */
  kokoroSelected: boolean;
  onSelectKokoro: () => void;
  onSelect: (index: number) => void;
  /** null previews the Kokoro voice. */
  onPreview: (voice: TtsVoice | null) => void;
  onClose: () => void;
};

/** A bottom sheet: the natural voice first, then whatever the device has installed. */
function VoicePicker({
  visible,
  voices,
  selectedIndex,
  kokoroSelected,
  onSelectKokoro,
  onSelect,
  onPreview,
  onClose,
}: VoicePickerProps) {
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const preview = (voice: TtsVoice | null) => (
    <IconButton icon="play-circle-outline" accessibilityLabel="Preview" onPress={() => onPreview(voice)} />
  );
  return (
    <Portal>
      <Modal
        visible={visible}
        onDismiss={onClose}
        contentContainerStyle={[
          styles.sheet,
          {backgroundColor: theme.colors.elevation.level1, paddingBottom: 12 + insets.bottom},
        ]}>
        <View style={[styles.handle, {backgroundColor: theme.colors.outlineVariant}]} />
        <Text variant="titleLarge" style={styles.title}>
          Voice
        </Text>
        <List.Item
          title="Natural voice"
          description="Built in · works offline"
          onPress={() => {
            onSelectKokoro();
            onClose();
          }}
          left={() => (
            <RadioButton.Android value="kokoro" status={kokoroSelected ? 'checked' : 'unchecked'} onPress={() => {
              onSelectKokoro();
              onClose();
            }} />
          )}
          right={() => preview(null)}
        />
        <Divider style={styles.divider} />
        <List.Subheader>Device voices</List.Subheader>
        <FlatList
          data={voices}
          keyExtractor={item => item.name}
          style={styles.list}
          ListEmptyComponent={
            <Text variant="bodyMedium" style={[styles.empty, {color: theme.colors.onSurfaceVariant}]}>
              No English voices installed. Add some in Android’s text-to-speech settings.
            </Text>
          }
          renderItem={({item, index}) => (
            <List.Item
              title={item.label ?? item.locale}
              titleNumberOfLines={1}
              description={`${item.locale} · ${item.requiresNetwork ? 'online' : 'offline'}`}
              onPress={() => {
                onSelect(index);
                onClose();
              }}
              left={() => (
                <RadioButton.Android
                  value={item.name}
                  status={!kokoroSelected && index === selectedIndex ? 'checked' : 'unchecked'}
                  onPress={() => {
                    onSelect(index);
                    onClose();
                  }}
                />
              )}
              right={() => preview(item)}
            />
          )}
        />
      </Modal>
    </Portal>
  );
}

const styles = StyleSheet.create({
  sheet: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    maxHeight: '75%',
    borderTopLeftRadius: 28,
    borderTopRightRadius: 28,
    paddingTop: 8,
  },
  handle: {
    alignSelf: 'center',
    width: 32,
    height: 4,
    borderRadius: 2,
    marginBottom: 8,
  },
  title: {
    paddingHorizontal: 24,
    paddingVertical: 8,
  },
  divider: {
    marginTop: 4,
  },
  list: {
    flexGrow: 0,
  },
  empty: {
    paddingHorizontal: 24,
    paddingVertical: 12,
  },
});

export default VoicePicker;
