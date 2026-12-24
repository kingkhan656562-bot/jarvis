/** Spoken acknowledgements, and the voice off switch. */
export const YES_BOSS = "Yes Boss";
export const OKAY_BOSS = "Okay Boss";

/** The whole request is "CODE 10", as a recogniser may write it. A sentence that only
 *  mentions it doesn't count. */
export function isCode10(text: string): boolean {
  return /^\s*(?:code|कोड|কোড)[\s-]*(?:10|ten|टेन|১০|টেন)[\s.!।]*$/i.test(text);
}
