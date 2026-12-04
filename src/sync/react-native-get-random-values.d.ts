// react-native-get-random-values@2.1.0 ships no types: the module's whole contract is the
// side effect it performs (polyfilling crypto.getRandomValues), so an empty declaration is
// exactly right — see src/sync/secureEnvelope.ts, which imports it first thing.
declare module 'react-native-get-random-values';