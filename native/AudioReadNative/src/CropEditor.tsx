import React, {useEffect, useMemo, useRef, useState} from 'react';
import {Image, NativeModules, PanResponder, StyleSheet, View, useWindowDimensions} from 'react-native';
import {Button, IconButton, Modal, Portal, Text, useTheme} from 'react-native-paper';
import {useSafeAreaInsets} from 'react-native-safe-area-context';
import {MAX_EDGE, NO_CROP, describeCrop, type PageCrop} from './crop';
import {CropShade} from './PdfView';

type RenderedPage = {uri: string; width: number; height: number};

const DocumentReader = NativeModules.DocumentReader as {
  renderPdfPage(id: string, pageIndex: number, targetWidth: number): Promise<RenderedPage>;
};

type Edge = keyof PageCrop;

type CropEditorProps = {
  bookId: string;
  pageCount: number;
  /** The page shown first: usually the one being read. */
  startPage: number;
  crop: PageCrop;
  onApply: (crop: PageCrop) => void;
  onDismiss: () => void;
};

/**
 * Set the margins skipped on every page of a PDF: drag each edge of the page
 * preview inwards past the header, footer or page numbers. The shaded areas
 * are what will not be read. Mount it only while open: it starts from [crop].
 */
function CropEditor({bookId, pageCount, startPage, crop, onApply, onDismiss}: CropEditorProps) {
  const theme = useTheme();
  const insets = useSafeAreaInsets();
  const [draft, setDraft] = useState<PageCrop>(crop);
  const [pageIndex, setPageIndex] = useState(startPage);
  const [rendered, setRendered] = useState<{index: number; page: RenderedPage} | null>(null);
  const page = rendered?.index === pageIndex ? rendered.page : null;

  useEffect(() => {
    let mounted = true;
    DocumentReader.renderPdfPage(bookId, pageIndex, 900)
      .then(p => mounted && setRendered({index: pageIndex, page: p}))
      .catch(() => {});
    return () => {
      mounted = false;
    };
  }, [bookId, pageIndex]);

  // Fit the page into the space left by the controls (and keep it usable in landscape).
  const window = useWindowDimensions();
  const aspect = page ? page.width / page.height : 1 / 1.414;
  const maxW = window.width - 48 - HANDLE;
  const maxH = Math.max(160, window.height - insets.top - insets.bottom - 300 - HANDLE);
  const width = Math.min(maxW, maxH * aspect);
  const height = width / aspect;

  // Drag gestures outlive a render, so they read the latest size and crop
  // through a ref rather than capturing stale values.
  const live = useRef({draft, width, height});
  useEffect(() => {
    live.current = {draft, width, height};
  });
  const responders = useMemo(() => {
    const make = (edge: Edge) => {
      let start = 0;
      return PanResponder.create({
        onStartShouldSetPanResponder: () => true,
        // Keep the drag even if the sheet or a scroll view wants the gesture.
        onPanResponderTerminationRequest: () => false,
        onPanResponderGrant: () => {
          start = live.current.draft[edge];
        },
        onPanResponderMove: (_, g) => {
          const {width: w, height: h} = live.current;
          const delta =
            edge === 'top' ? g.dy / h : edge === 'bottom' ? -g.dy / h : edge === 'left' ? g.dx / w : -g.dx / w;
          const value = Math.round(Math.min(MAX_EDGE, Math.max(0, start + delta)) * 200) / 200;
          setDraft(d => ({...d, [edge]: value}));
        },
      });
    };
    // `make` reads the ref only inside gesture callbacks, never during render.
    // eslint-disable-next-line react-hooks/refs
    return {top: make('top'), bottom: make('bottom'), left: make('left'), right: make('right')};
  }, []);

  const handle = (edge: Edge) => {
    const horizontal = edge === 'top' || edge === 'bottom';
    const position = horizontal
      ? {left: 0, width, top: (edge === 'top' ? draft.top * height : height - draft.bottom * height) - HANDLE / 2}
      : {top: 0, height, left: (edge === 'left' ? draft.left * width : width - draft.right * width) - HANDLE / 2};
    return (
      <View
        key={edge}
        {...responders[edge].panHandlers}
        accessibilityLabel={`Crop ${edge}`}
        style={[horizontal ? styles.hHandle : styles.vHandle, position]}>
        <View
          style={[horizontal ? styles.hLine : styles.vLine, {backgroundColor: theme.colors.primary}]}
        />
        <View style={[styles.grip, {backgroundColor: theme.colors.primary}]} />
      </View>
    );
  };

  return (
    <Portal>
      <Modal
        visible
        onDismiss={onDismiss}
        contentContainerStyle={[
          styles.sheet,
          {backgroundColor: theme.colors.elevation.level1, paddingBottom: 16 + insets.bottom},
        ]}>
        <Text variant="titleLarge" style={styles.title}>
          Crop pages
        </Text>
        <Text variant="bodyMedium" style={[styles.hint, {color: theme.colors.onSurfaceVariant}]}>
          Drag the edges past headers, footers and page numbers. Shaded areas are skipped on every page.
        </Text>

        {/* Padded by half a handle, so a handle at the very edge is still fully touchable. */}
        <View style={{padding: HANDLE / 2}}>
          <View style={[styles.stage, {width, height}]}>
            {page ? (
              <Image source={{uri: page.uri}} style={{width, height}} resizeMode="contain" />
            ) : (
              <View style={{width, height, backgroundColor: '#ffffff'}} />
            )}
            <CropShade crop={draft} width={width} height={height} />
          </View>
          <View style={[styles.handles, {left: HANDLE / 2, top: HANDLE / 2, width, height}]}>
            {(['top', 'bottom', 'left', 'right'] as const).map(handle)}
          </View>
        </View>

        <View style={styles.pageRow}>
          <IconButton
            icon="chevron-left"
            accessibilityLabel="Previous page"
            disabled={pageIndex <= 0}
            onPress={() => setPageIndex(i => Math.max(0, i - 1))}
          />
          <Text variant="labelLarge">
            Page {pageIndex + 1} of {pageCount}
          </Text>
          <IconButton
            icon="chevron-right"
            accessibilityLabel="Next page"
            disabled={pageIndex >= pageCount - 1}
            onPress={() => setPageIndex(i => Math.min(pageCount - 1, i + 1))}
          />
        </View>
        <Text variant="bodySmall" style={[styles.summary, {color: theme.colors.onSurfaceVariant}]}>
          {describeCrop(draft)}
        </Text>

        <View style={styles.actions}>
          <Button onPress={() => setDraft(NO_CROP)}>Reset</Button>
          <View style={styles.spacer} />
          <Button onPress={onDismiss}>Cancel</Button>
          <Button mode="contained" onPress={() => onApply(draft)}>
            Apply
          </Button>
        </View>
      </Modal>
    </Portal>
  );
}

const HANDLE = 32;

const styles = StyleSheet.create({
  sheet: {
    position: 'absolute',
    left: 0,
    right: 0,
    bottom: 0,
    top: 0,
    paddingTop: 16,
    alignItems: 'center',
  },
  title: {
    alignSelf: 'stretch',
    paddingHorizontal: 24,
  },
  hint: {
    alignSelf: 'stretch',
    paddingHorizontal: 24,
    marginTop: 4,
    marginBottom: 12,
  },
  stage: {
    overflow: 'hidden',
    borderRadius: 4,
  },
  handles: {
    position: 'absolute',
  },
  hHandle: {
    position: 'absolute',
    height: HANDLE,
    justifyContent: 'center',
    alignItems: 'center',
  },
  vHandle: {
    position: 'absolute',
    width: HANDLE,
    justifyContent: 'center',
    alignItems: 'center',
  },
  hLine: {
    position: 'absolute',
    left: 0,
    right: 0,
    height: 2,
  },
  vLine: {
    position: 'absolute',
    top: 0,
    bottom: 0,
    width: 2,
  },
  grip: {
    width: 14,
    height: 14,
    borderRadius: 7,
  },
  pageRow: {
    flexDirection: 'row',
    alignItems: 'center',
    marginTop: 4,
  },
  summary: {
    marginBottom: 4,
  },
  actions: {
    flexDirection: 'row',
    alignSelf: 'stretch',
    paddingHorizontal: 16,
    gap: 8,
    marginTop: 'auto',
  },
  spacer: {
    flex: 1,
  },
});

export default CropEditor;
