import { useEffect, useState } from 'react';
import { Image, StyleSheet, View } from 'react-native';
import { collection, doc, onSnapshot, query, runTransaction, serverTimestamp } from 'firebase/firestore';

import { Button, Card, Text } from '@/components/ui';
import { db } from '@/sync/remote';
import { newId } from '@/sync/ids';
import { radius, spacing, useTheme } from '@/theme';

/**
 * Photo and screenshot check-ins as a thumb grid with a request on each tile.
 * Rebuild of the retired PhotoCheckin sheet: same Firestore paths (the latest shared image per
 * slot, plus the pending request record), lifted into a compact Sentra-branded panel.
 */

const KINDS = [
  { kind: 'photo', path: ['photos', 'latest'] as const, field: 'jpeg', title: 'Photo check-in', verb: 'photo' },
  { kind: 'screen', path: ['photos', 'screen'] as const, field: 'jpeg', title: 'Screen check-in', verb: 'screenshot' },
] as const;

type Kind = (typeof KINDS)[number]['kind'];

export function CheckinPanel({ family, child, author }: { family: string; child: string; author?: string }) {
  const { colors } = useTheme();
  const [shared, setShared] = useState<Partial<Record<Kind, string>>>({});
  const [pending, setPending] = useState<Partial<Record<Kind, boolean>>>({});
  const [status, setStatus] = useState('');

  useEffect(() => {
    const stops = KINDS.map((slot) =>
      onSnapshot(
        doc(db(), 'families', family, 'children', child, ...slot.path),
        (snap) => setShared((prev) => ({ ...prev, [slot.kind]: (snap.get(slot.field) as string | undefined) ?? '' })),
        () => setStatus('Unable to load this check-in.'),
      ),
    );
    const stopRequests = onSnapshot(
      query(collection(db(), 'families', family, 'children', child, 'checkinRequests')),
      (snap) =>
        setPending(
          Object.fromEntries(snap.docs.map((item) => [item.id, item.get('state') === 'pending'])) as Partial<
            Record<Kind, boolean>
          >,
        ),
      () => setPending({}),
    );
    return () => {
      stops.forEach((stop) => stop());
      stopRequests();
    };
  }, [family, child]);

  async function request(kind: Kind, verb: string) {
    if (!author) return;
    setStatus('');
    try {
      const ref = doc(db(), 'families', family, 'children', child, 'checkinRequests', kind);
      const id = newId('req');
      await runTransaction(db(), async (tx) => {
        if ((await tx.get(ref)).get('state') === 'pending') return;
        tx.set(ref, { id, state: 'pending', by: author, at: serverTimestamp() });
      });
      setStatus(`Requested a ${verb}. It appears here once it is shared.`);
    } catch {
      setStatus('Could not send the request. Check family access and retry.');
    }
  }

  return (
    <Card style={styles.card}>
      <Text variant="title">Check-ins</Text>
      <Text variant="small" tone="muted">
        Ask for a look at where they are, or open the latest one they shared.
      </Text>
      <View style={styles.grid}>
        {KINDS.map((slot) => {
          const image = shared[slot.kind];
          const isPending = !!pending[slot.kind];
          return (
            <View key={slot.kind} style={styles.tile}>
              <View style={[styles.thumb, { backgroundColor: colors.surfaceAlt, borderColor: colors.border }]}>
                {image ? (
                  <Image
                    accessibilityLabel={slot.title}
                    resizeMode="cover"
                    style={styles.image}
                    source={{ uri: 'data:image/jpeg;base64,' + image }}
                  />
                ) : (
                  <Text variant="tiny" tone="faint" center style={styles.thumbEmpty}>
                    No {slot.verb} yet
                  </Text>
                )}
              </View>
              <Text variant="tiny" tone="muted" center numberOfLines={1}>
                {slot.title}
              </Text>
              {author ? (
                <Button
                  label={isPending ? 'Requested' : 'Request'}
                  size="sm"
                  variant={isPending ? 'secondary' : 'primary'}
                  disabled={isPending}
                  onPress={() => request(slot.kind, slot.verb)}
                />
              ) : null}
            </View>
          );
        })}
      </View>
      {status ? (
        <Text variant="small" tone="muted" accessibilityLiveRegion="polite">
          {status}
        </Text>
      ) : null}
    </Card>
  );
}

const styles = StyleSheet.create({
  card: { gap: spacing.sm, marginBottom: spacing.lg },
  grid: { flexDirection: 'row', gap: spacing.md, marginTop: spacing.xs },
  tile: { flex: 1, gap: 6 },
  thumb: {
    aspectRatio: 1,
    borderRadius: radius.card,
    borderWidth: StyleSheet.hairlineWidth,
    alignItems: 'center',
    justifyContent: 'center',
    overflow: 'hidden',
  },
  image: { width: '100%', height: '100%' },
  thumbEmpty: { paddingHorizontal: spacing.sm },
});