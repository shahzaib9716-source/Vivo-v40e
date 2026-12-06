import { useLink } from '@/sync/link';
import { useCallback, useEffect, useState } from 'react';
import { AppState, Button, Linking, Platform, View } from 'react-native';
import { useFocusEffect } from 'expo-router';
import { Card, SectionLabel, Text, Toggle } from '@/components/ui';
import { device, type DevicePermissions } from '@/sync/androidDevice';

export function ChildDevicePermissions() {
  const link = useLink();
  const [status, setStatus] = useState<{ values: DevicePermissions; checkedAt: number }>();
  const [error, setError] = useState('');
  const refresh = useCallback(async () => {
    if (!device?.permissionStatus) return;
    setError('');
    try {
      setStatus({ values: await device.permissionStatus(), checkedAt: Date.now() });
    } catch {
      setStatus(undefined);
      setError('Android permission status could not be checked. Try Refresh.');
    }
  }, []);
  useFocusEffect(useCallback(() => {
    void refresh();
    const subscription = AppState.addEventListener('change', state => {
      if (state === 'active') void refresh();
    });
    return () => subscription.remove();
  }, [refresh]));

  if (Platform.OS !== 'android') return null;
  const values = status?.values;
  function open(action: () => Promise<unknown>) {
    setError('');
    void action().catch(() => setError('This settings screen is unavailable on your phone. Open Android Settings to manage permissions.'));
  }

  return <>
    <SectionLabel>Child device permissions</SectionLabel>
    <Card>
      {!device?.permissionStatus ? <Text>Install an updated Sentra Android build to check device permissions here.</Text> : (
        <View style={{ gap: 10 }}>
          <Text accessibilityLiveRegion="polite">{status ? 'Last checked ' + new Date(status.checkedAt).toLocaleString() : 'Waiting for Android permission status'}</Text>
          <Text>Usage Access · {label(values?.usage, 'Granted', 'Required for usage reports')}</Text>
          <Button title="Open Usage Access" onPress={() => open(async () => device?.openUsageSettings())} />
          <Text>Foreground location · {label(values?.location, 'Granted', 'Required for GPS sharing')}</Text>
          <Text>Trip sharing · A trip you start can continue for 30 minutes with a visible Android notification.</Text>
          <Text>Notifications · {label(values?.notifications, 'Allowed', 'Disabled')}</Text>
          <Button title="Open Sentra app settings" onPress={() => open(Linking.openSettings)} />
          {device.requestScreeningRole && values && <>
            <Text>Local call setting · {values.screeningRole && values.screeningEnabled ? 'Blocking incoming numbers outside contacts' : 'Off'}</Text>
            <Text>Android sends eligible incoming numbers outside your contacts to Sentra. Calls with hidden caller ID follow your dialer settings.</Text>
            {values.screeningRole ? <Button title={values.screeningEnabled ? 'Turn off non-contact call blocking' : 'Block incoming non-contact calls'}
              onPress={() => open(async () => { await device?.setScreeningEnabled?.(!values.screeningEnabled); await refresh(); })} />
              : <Button title="Choose call screening app" onPress={() => open(async () => device?.requestScreeningRole?.())} />}
          </>}
          {link.role === 'child' && link.familyId && link.childId && link.account && <HandsetCallConsent key={link.familyId + '/' + link.childId + '/' + link.account.uid} scope={[link.familyId, link.childId, link.account.uid].join('/')} />}
          <Text>Device Administrator · {label(values?.admin, 'Active', 'Inactive')}</Text>
          {values && !values.admin && device.openAdminActivation && <Button title="Review Android administrator activation" onPress={() => open(async () => device?.openAdminActivation?.())} />}
          <Text>Device Owner · {label(values?.owner, 'Enrolled', 'Enrollment required for enforcement')}</Text>
          <Text>Battery optimization · {label(values?.batteryExempt, 'Exempt', 'Android battery optimization applies')}</Text>
          <Text>Vivo background and autostart controls are managed in Funtouch OS settings.</Text>
          {device.openBatterySettings && <Button title="Open battery optimization settings" onPress={() => open(async () => device?.openBatterySettings?.())} />}
          <Button title="Refresh permissions" onPress={() => void refresh()} />
          {error && <Text accessibilityLiveRegion="polite">{error}</Text>}
        </View>
      )}
    </Card>
  </>;
}


/**
 * "Let my parent manage non-contact call blocking" — the consent switch that lived in the
 * retired FamilyCallSettings sheet, rebuilt inline. It only writes this phone's own consent
 * record, so nothing leaves the device without the tap.
 */
function HandsetCallConsent({ scope }: { scope: string }) {
  const [opted, setOpted] = useState<boolean>();
  const [error, setError] = useState('');
  useEffect(() => {
    let active = true;
    void device?.familyCallConsent
      ?.(scope)
      .then((value) => { if (active) setOpted(value); })
      .catch(() => { if (active) setError('Unable to read call settings.'); });
    return () => { active = false; };
  }, [scope]);

  if (!device?.setFamilyCallConsent) return null;
  async function change(next: boolean) {
    try {
      await device?.setFamilyCallConsent?.(scope, next);
      setOpted(next);
      setError('');
    } catch {
      setError('Unable to save this choice.');
    }
  }
  return (
    <>
      <Text>Let my parent manage non-contact call blocking on this phone</Text>
      <Toggle accessibilityLabel="Use family call screening settings" value={opted === true} disabled={opted == null} onChange={change} />
      {opted ? <Text>A saved family rule takes priority over the local call setting while this switch is on.</Text> : null}
      {error ? <Text accessibilityLiveRegion="polite">{error}</Text> : null}
    </>
  );
}

function label(value: boolean | undefined, enabled: string, disabled: string) {
  return value === undefined ? 'Unknown' : value ? enabled : disabled;
}
