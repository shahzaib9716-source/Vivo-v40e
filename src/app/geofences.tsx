import { useState } from 'react';
import { Pressable, StyleSheet, View } from 'react-native';
import { Feather } from '@expo/vector-icons';

import { PlaceMap } from '@/components/PlaceMap';
import { Button, Card, DataNote, Field, Header, IconBadge, IconButton, InlineConfirm, Screen, SectionLabel, Text, TextField, Toggle } from '@/components/ui';
import { useStore } from '@/state/store';
import { categoryColors, radius, spacing, useTheme } from '@/theme';

/** "Mia is here now", "Mia and Leo are here now" */
function hereNow(names: string[]) {
  if (names.length === 0) return null;
  if (names.length === 1) return `${names[0]} is here now`;
  return `${names.slice(0, -1).join(', ')} and ${names[names.length - 1]} are here now`;
}

export default function Geofences() {
  const { colors } = useTheme();
  const { places, children, togglePlaceAlert, removePlace, live } = useStore();
  const [confirmId, setConfirmId] = useState<string | null>(null);

  const count = places.length;
  const mapLabel = count === 0 ? 'No places yet' : `${count} ${count === 1 ? 'place' : 'places'}`;
  const [adding, setAdding] = useState(false);
  const openAdd = () => setAdding(true);
  const closeAdd = () => setAdding(false);

  return (
    <Screen>
      <Header back title="Places & Geofences" subtitle={live ? 'Saved places for your family' : 'Get alerts on arrival and departure'} />
      <DataNote about="location" />
      {adding ? <AddPlaceForm onCancel={closeAdd} onSaved={closeAdd} /> : null}

      <View style={[styles.map, { borderColor: colors.border }]}>
        <PlaceMap height={180} label={mapLabel} markers={places.map((p) => ({ id: p.id, icon: p.icon }))} />
      </View>

      {count === 0 ? (
        <Card style={styles.empty}>
          <IconBadge name="map-marker-radius" family="mci" color={categoryColors.geofence} size={60} />
          <Text variant="h3" center style={{ marginTop: spacing.sm }}>
            No saved places
          </Text>
          <Text variant="body" tone="muted" center>
            {live ? 'Add home, school or practice to keep them in your family’s list. Add coordinates to receive in-app arrival and departure alerts during foreground sharing.' : 'Add home, school or practice to get a heads-up when your child arrives or leaves.'}
          </Text>
          <Button label="Add a place" icon="plus" onPress={openAdd} style={{ marginTop: spacing.md }} />
        </Card>
      ) : (
        <>
          <SectionLabel>Saved places</SectionLabel>
          <View style={styles.list}>
            {places.map((p) => {
              // Who is at a place is only known in the sample data: a real family's phones send no location.
              const here = live ? null : hereNow(children.filter((c) => c.place === p.name).map((c) => c.name.split(' ')[0]));
              const confirming = confirmId === p.id;
              return (
                <Card key={p.id}>
                  <View style={styles.head}>
                    <IconBadge name={p.icon} family="mci" color={categoryColors.geofence} size={46} />
                    <View style={styles.flex}>
                      <Text variant="title" numberOfLines={1}>
                        {p.name}
                      </Text>
                      <Text variant="small" tone="muted" numberOfLines={1}>
                        {p.radius} m radius{live && (p.latitude == null ? ' · coordinates missing' : ` · ${p.latitude.toFixed(4)}, ${p.longitude?.toFixed(4)}`)}
                      </Text>
                    </View>
                    {confirming ? null : <IconButton icon="trash-2" label={`Remove ${p.name}`} onPress={() => setConfirmId(p.id)} />}
                  </View>

                  {here ? (
                    <View style={[styles.here, { backgroundColor: colors.successSoft }]}>
                      <View style={[styles.hereDot, { backgroundColor: colors.success }]} />
                      <Text variant="tiny" color={colors.success}>
                        {here}
                      </Text>
                    </View>
                  ) : null}

                  <View style={[styles.alerts, { borderTopColor: colors.border }]}>
                    <View style={styles.alertRow}>
                      <Feather name="log-in" size={15} color={colors.textMuted} />
                      <Text variant="small" tone="muted" style={styles.flex}>
                        Alert on arrival
                      </Text>
                      <Toggle value={p.arrive} onChange={() => togglePlaceAlert(p.id, 'arrive')} accessibilityLabel={`Alert on arrival at ${p.name}`} />
                    </View>
                    <View style={styles.alertRow}>
                      <Feather name="log-out" size={15} color={colors.textMuted} />
                      <Text variant="small" tone="muted" style={styles.flex}>
                        Alert on departure
                      </Text>
                      <Toggle value={p.leave} onChange={() => togglePlaceAlert(p.id, 'leave')} accessibilityLabel={`Alert on departure from ${p.name}`} />
                    </View>
                  </View>

                  {confirming ? (
                    <InlineConfirm
                      title={`Remove “${p.name}”?`}
                      detail={live ? 'It is removed from your family’s list.' : 'You’ll stop getting arrival and departure alerts for it.'}
                      onCancel={() => setConfirmId(null)}
                      onConfirm={() => {
                        removePlace(p.id);
                        setConfirmId(null);
                      }}
                    />
                  ) : null}
                </Card>
              );
            })}
          </View>

          <Button label="Add a place" icon="plus" variant="secondary" onPress={openAdd} />
        </>
      )}

      <View style={styles.note}>
        <Feather name="shield" size={14} color={colors.textFaint} style={styles.noteIcon} />
        <Text variant="small" tone="faint" style={styles.flex}>
          {live
            ? 'Place alerts use foreground GPS updates shared from Me. Older places without coordinates need to be recreated.'
            : 'Location sharing is never hidden. Your child can always see that it is on under “What’s shared”.'}
        </Text>
      </View>
    </Screen>
  );
}

const styles = StyleSheet.create({
  flex: { flex: 1 },
  map: { borderRadius: radius.lg, overflow: 'hidden', borderWidth: StyleSheet.hairlineWidth, marginBottom: spacing.xl },
  list: { gap: spacing.sm, marginBottom: spacing.xl },
  head: { flexDirection: 'row', alignItems: 'center', gap: spacing.md },
  here: {
    flexDirection: 'row',
    alignItems: 'center',
    alignSelf: 'flex-start',
    gap: 6,
    paddingHorizontal: 9,
    paddingVertical: 4,
    borderRadius: radius.pill,
    marginTop: spacing.md,
  },
  hereDot: { width: 6, height: 6, borderRadius: radius.pill },
  alerts: { marginTop: spacing.md, paddingTop: spacing.sm, borderTopWidth: StyleSheet.hairlineWidth },
  alertRow: { flexDirection: 'row', alignItems: 'center', gap: spacing.sm, paddingVertical: 6 },
  empty: { alignItems: 'center', gap: spacing.xs, paddingVertical: spacing.xxxl, paddingHorizontal: spacing.xl },
  note: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.lg, paddingHorizontal: spacing.xs },
  noteIcon: { marginTop: 2 },
  radii: { flexDirection: 'row', gap: spacing.sm },
  radiusChip: {
    flex: 1,
    height: 44,
    alignItems: 'center',
    justifyContent: 'center',
    borderRadius: radius.pill,
    borderWidth: 1,
  },
  formActions: { flexDirection: 'row', gap: spacing.sm, marginTop: spacing.sm },
});

/** The add-a-place sheet, inline: a name, a radius and the two alerts, straight into the store. */
function AddPlaceForm({ onCancel, onSaved }: { onCancel: () => void; onSaved: () => void }) {
  const { colors } = useTheme();
  const { addPlace } = useStore();
  const [name, setName] = useState('');
  const [radiusM, setRadiusM] = useState(250);
  const [arrive, setArrive] = useState(true);
  const [leave, setLeave] = useState(true);
  const [tried, setTried] = useState(false);
  const clean = name.trim();

  function save() {
    setTried(true);
    if (!clean) return;
    addPlace({ name: clean, icon: 'map-marker-radius', radius: radiusM, arrive, leave });
    onSaved();
  }

  return (
    <Card style={{ marginBottom: spacing.xl, gap: spacing.sm }}>
      <Text variant="title">New place</Text>
      <Text variant="small" tone="muted">
        Give it a name and how far around it counts as “there”.
      </Text>
      <Field label="Name" error={tried && !clean ? 'Give the place a name' : undefined}>
        <TextField
          value={name}
          onChangeText={setName}
          placeholder="Home, school, practice…"
          maxLength={40}
          autoCapitalize="words"
          returnKeyType="done"
          onSubmitEditing={save}
          accessibilityLabel="Place name"
        />
      </Field>
      <Field label="Radius">
        <View style={styles.radii}>
          {[100, 250, 500, 1000].map((value) => {
            const on = radiusM === value;
            return (
              <Pressable
                key={value}
                onPress={() => setRadiusM(value)}
                accessibilityRole="radio"
                accessibilityState={{ selected: on }}
                accessibilityLabel={`${value} metres`}
                style={({ pressed }) => [
                  styles.radiusChip,
                  { backgroundColor: on ? categoryColors.geofence + '26' : colors.surfaceAlt, borderColor: on ? categoryColors.geofence : colors.border },
                  pressed && { opacity: 0.7 },
                ]}>
                <Text variant="smallStrong" tone={on ? 'default' : 'muted'}>
                  {value >= 1000 ? `${value / 1000} km` : `${value} m`}
                </Text>
              </Pressable>
            );
          })}
        </View>
      </Field>
      <View style={styles.alertRow}>
        <Feather name="log-in" size={15} color={colors.textMuted} />
        <Text variant="small" tone="muted" style={styles.flex}>
          Alert on arrival
        </Text>
        <Toggle value={arrive} onChange={setArrive} accessibilityLabel="Alert on arrival" />
      </View>
      <View style={styles.alertRow}>
        <Feather name="log-out" size={15} color={colors.textMuted} />
        <Text variant="small" tone="muted" style={styles.flex}>
          Alert on departure
        </Text>
        <Toggle value={leave} onChange={setLeave} accessibilityLabel="Alert on departure" />
      </View>
      <View style={styles.formActions}>
        <Button label="Cancel" size="sm" variant="secondary" onPress={onCancel} style={styles.flex} />
        <Button label="Add place" size="sm" icon="check" onPress={save} style={styles.flex} />
      </View>
    </Card>
  );
}
