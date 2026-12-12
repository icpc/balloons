import { createSlice, PayloadAction } from '@reduxjs/toolkit';
import { Contest } from '../types';

const initialState: Contest = {
  name: '...',
  teams: [],
  problems: [],
  balloonColors: [],
};

export const problemsSlice = createSlice({
  name: 'problems',
  initialState,
  reducers: {
    setContest: (_, action: PayloadAction<Contest>) => action.payload,
  },
});

export const { setContest } = problemsSlice.actions;
export default problemsSlice.reducer;
